/*
 * Copyright (c) 2021, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGConnection;
import org.postgresql.core.ServerVersion;
import org.postgresql.fastpath.Fastpath;
import org.postgresql.fastpath.FastpathArg;
import org.postgresql.largeobject.LargeObject;
import org.postgresql.largeobject.LargeObjectManager;
import org.postgresql.test.TestUtil;
import org.postgresql.test.util.StrangeInputStream;
import org.postgresql.test.util.StrangeOutputStream;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

class LargeObjectManagerTest {

  /*
   * It is possible for PostgreSQL to send a ParameterStatus message after an ErrorResponse
   * Receiving such a message should not lead to an invalid connection state
   * See https://github.com/pgjdbc/pgjdbc/issues/2237
   *
   * Note: This test is skipped when autosave is enabled because with autosave, a savepoint
   * is created before the SET statement. When a subsequent error occurs, PostgreSQL doesn't
   * send ParameterStatus to reset the parameter because it expects the client might
   * ROLLBACK TO SAVEPOINT to recover. This is expected autosave behavior - protecting
   * previous successful statements from being rolled back.
   */
  @Test
  void openWithErrorAndSubsequentParameterStatusMessageShouldLeaveConnectionInUsableStateAndUpdateParameterStatus() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0));
      assumeTrue(con.getAutosave() == AutoSave.NEVER,
          "Test requires autosave=never because autosave creates savepoints that prevent "
              + "PostgreSQL from sending ParameterStatus on error");
      con.setAutoCommit(false);
      String originalApplicationName = con.getParameterStatus("application_name");
      try (Statement statement = con.createStatement()) {
        statement.execute("begin;");
        // Set transaction application_name to trigger ParameterStatus message after error
        // https://www.postgresql.org/docs/14/protocol-flow.html#PROTOCOL-ASYNC
        String updatedApplicationName = "LargeObjectManagerTest-application-name";
        statement.execute("set application_name to '" + updatedApplicationName + "'");

        LargeObjectManager loManager = con.getLargeObjectAPI();
        try {
          loManager.open(0, false);
          fail("Succeeded in opening a nonexistent large object");
        } catch (PSQLException e) {
          assertEquals(PSQLState.UNDEFINED_OBJECT.getState(), e.getSQLState());
        }

        // Should be reset to original application name
        assertEquals(originalApplicationName, con.getParameterStatus("application_name"));
      }
    }
  }


  /**
   * Writes data into a large object and reads it back.
   * The verifications are:
   *  1) input size should match the output size
   *  2) input checksum should match the output checksum
   */
  @Test
  void objectWriteThenRead() throws Throwable {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      // LO is not supported in auto-commit mode
      con.setAutoCommit(false);
      LargeObjectManager lom = con.unwrap(PGConnection.class).getLargeObjectAPI();
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
      for (int i = 0; i < 100000 && System.currentTimeMillis() < deadline; i++) {
        long seed = ThreadLocalRandom.current().nextLong();
        objectWriteThenRead(lom, seed, md);
        // Creating too many large objects in a single transaction might lead to "ERROR: out of shared memory"
        if (i % 1000 == 0) {
          con.commit();
        }
      }
    }
  }

  private final byte[][] buffers = new byte[][]{new byte[1024], new byte[8192], new byte[128 * 1024]};

  private void objectWriteThenRead(LargeObjectManager lom, long seed, MessageDigest md) throws SQLException, IOException {
    long loId = lom.createLO();
    try (LargeObject lo = lom.open(loId)) {
      Random rnd = new Random(seed);
      int expectedLength = rnd.nextInt(1000000);
      // Write data to the stream
      // We do not use try-with-resources as closing the output stream would close the large object
      OutputStream os = lo.getOutputStream();
      {
        byte[] buf = new byte[Math.min(256 * 1024, expectedLength)];
        // Do not use try-with-resources to avoid closing the large object
        StrangeOutputStream fs = new StrangeOutputStream(os, rnd.nextLong(), 0.1);
        {
          int len = expectedLength;
          while (len > 0) {
            int writeSize = Math.min(buf.length, len);
            rnd.nextBytes(buf);
            md.update(buf, 0, writeSize);
            fs.write(buf, 0, writeSize);
            len -= writeSize;
          }
          fs.flush();
        }
      }
      // Verify the size of the resulting blob
      assertEquals(expectedLength, lo.tell(), "Lob position after writing the data");

      // Rewing the position to the beginning
      // Ideally, .getInputStream should start reading from the beginning, however, it is not the
      // case yet
      lo.seek(0);

      // Read out the data and verify its contents
      byte[] expectedChecksum = md.digest();
      md.reset();
      int actualLength = 0;
      // Do not use try-with-resources to avoid closing the large object
      InputStream is = lo.getInputStream();
      {
        try (StrangeInputStream fs = new StrangeInputStream(rnd.nextLong(), is)) {
          while (true) {
            int bufferIndex = rnd.nextInt(buffers.length);
            byte[] buf = buffers[bufferIndex];
            int read = fs.read(buf);
            if (read == -1) {
              break;
            }
            actualLength += read;
            md.update(buf, 0, read);
          }
        }
        byte[] actualChecksum = md.digest();
        if (!Arrays.equals(expectedChecksum, actualChecksum)) {
          fail("Checksum of the input and output streams mismatch."
              + " Input actualLength: " + expectedLength
              + ", output actualLength: " + actualLength
              + ", test seed: " + seed
              + ", large object id: " + loId
          );
        }
      }
    } catch (Throwable t) {
      String message = "Test seed is " + seed;
      t.addSuppressed(new Throwable(message) {
        @Override
        public Throwable fillInStackTrace() {
          return this;
        }
      });
      throw t;
    } finally {
      lom.delete(loId);
    }
  }

  /**
   * A genuine auto-commit connection (autoCommit=true and no open transaction) must still refuse
   * large object operations: the {@code lo_*} handles would be scoped to a transaction that gets
   * committed away immediately. This pins the negative side of the {@code requireTransaction()}
   * guard so a future refactoring cannot silently drop it.
   *
   * @see <a href="https://github.com/pgjdbc/pgjdbc/issues/4309">Issue #4309</a>
   */
  @Test
  void refusesInAutoCommitModeWithoutTransaction() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assertTrue(con.getAutoCommit(), "Connection is expected to start in auto-commit mode");

      LargeObjectManager lom = con.getLargeObjectAPI();

      PSQLException createException =
          assertThrows(PSQLException.class, lom::createLO,
              "createLO() must be refused in auto-commit mode with no open transaction");
      assertEquals(PSQLState.NO_ACTIVE_SQL_TRANSACTION.getState(), createException.getSQLState(),
          "SQLState of the auto-commit refusal");

      assertThrows(PSQLException.class, () -> lom.open(1L, LargeObjectManager.READWRITE),
          "open() must be refused in auto-commit mode with no open transaction");
    }
  }

  /**
   * Verifies that {@link LargeObject#read(byte[], int, int)} stores the data at the requested
   * offset, does not touch the rest of the buffer, and reports short reads correctly.
   * See https://github.com/pgjdbc/pgjdbc/issues/3043
   */
  @Test
  void readIntoUserBuffer() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      con.setAutoCommit(false);
      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      try {
        byte[] data = new byte[1000];
        new Random(42).nextBytes(data);
        try (LargeObject lo = lom.open(loId, LargeObjectManager.WRITE)) {
          lo.write(data);
        }
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          // Read into the middle of a larger buffer; the padding must stay untouched
          byte[] buf = new byte[data.length + 20];
          Arrays.fill(buf, (byte) 0x5A);
          assertEquals(data.length, lo.read(buf, 10, data.length),
              "read(buf, 10, len) should read the full large object");
          assertEquals(0, lo.read(buf, 0, buf.length),
              "read(...) at the end of the large object should return 0");
          for (int i = 0; i < 10; i++) {
            assertEquals((byte) 0x5A, buf[i], "buf[" + i + "] before the offset must stay untouched");
            assertEquals((byte) 0x5A, buf[buf.length - 1 - i],
                "buf[" + (buf.length - 1 - i) + "] after the data must stay untouched");
          }
          assertEquals(Arrays.toString(data),
              Arrays.toString(Arrays.copyOfRange(buf, 10, 10 + data.length)),
              "data read into the middle of the buffer should match the data written");
        }
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          // Request more bytes than the large object has: a short read is expected
          byte[] buf = new byte[data.length * 2];
          assertEquals(data.length, lo.read(buf, 0, buf.length),
              "read(...) with len larger than the large object should return the actual size");
          assertEquals(Arrays.toString(data),
              Arrays.toString(Arrays.copyOfRange(buf, 0, data.length)),
              "short read should still return the large object contents");
        }
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          byte[] buf = new byte[10];
          // A length past the end of the array is allowed: it means "read whatever is left".
          // The object still holds more than the array does, so this one cannot be stored
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, 5, 10),
              "a result larger than the room left must be reported, not stored");
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, 0, -1),
              "read(...) with negative len should throw instead of silently returning 0");
        }
      } finally {
        lom.delete(loId);
        con.commit();
      }
    }
  }

  /**
   * Verifies the contract of {@link Fastpath#fastpath(String, FastpathArg[], byte[], int, int)}
   * when the function result is larger than the caller-provided buffer: nothing is stored into
   * the buffer, an exception is raised, and the connection stays usable because the oversized
   * response is consumed from the protocol stream.
   */
  @Test
  void fastpathResultLargerThanUserBufferThrowsAndKeepsConnectionUsable() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      con.setAutoCommit(false);
      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      try {
        byte[] data = new byte[100];
        new Random(7).nextBytes(data);
        try (LargeObject lo = lom.open(loId, LargeObjectManager.WRITE)) {
          lo.write(data);
        }
        // getLargeObjectAPI() has already registered lo_open/loread OIDs in the shared Fastpath
        Fastpath fp = con.getFastpathAPI();
        int fd = fp.getInteger("lo_open",
            new FastpathArg[]{new FastpathArg((int) loId), new FastpathArg(LargeObjectManager.READ)});
        byte[] small = new byte[10];
        PSQLException e = assertThrows(PSQLException.class,
            () -> fp.fastpath("loread",
                new FastpathArg[]{new FastpathArg(fd), new FastpathArg(data.length)},
                small, 0, small.length),
            "a result larger than the destination buffer must raise an exception");
        assertEquals(PSQLState.INVALID_PARAMETER_VALUE.getState(), e.getSQLState(),
            "the caller sized the buffer, so this is not an internal error");
        assertArrayEquals(new byte[10], small,
            "the destination buffer must stay untouched when the result does not fit");
        // The oversized response was drained, so the connection must remain usable
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          byte[] buf = new byte[data.length];
          assertEquals(data.length, lo.read(buf, 0, buf.length),
              "the connection must stay usable after the oversized fastpath response");
          assertArrayEquals(data, buf, "data must still be readable in full");
        }
      } finally {
        lom.delete(loId);
        con.commit();
      }
    }
  }

  /**
   * Verifies that {@link Fastpath#fastpath(String, FastpathArg[], byte[], int, int)} rejects a
   * range outside the caller-provided buffer before it sends the request.
   *
   * <p>The check cannot be left to the array store: the response is read into the buffer one
   * socket read at a time, so an overrun would surface halfway through a message and park the
   * connection there. The call after the rejected one is what proves it did not.</p>
   */
  @Test
  void fastpathRejectsRangeOutsideUserBuffer() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      con.setAutoCommit(false);
      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      try {
        byte[] data = new byte[100];
        new Random(11).nextBytes(data);
        try (LargeObject lo = lom.open(loId, LargeObjectManager.WRITE)) {
          lo.write(data);
        }
        Fastpath fp = con.getFastpathAPI();
        int fd = fp.getInteger("lo_open",
            new FastpathArg[]{new FastpathArg((int) loId), new FastpathArg(LargeObjectManager.READ)});
        FastpathArg[] readArgs = {new FastpathArg(fd), new FastpathArg(data.length)};
        byte[] small = new byte[10];

        assertThrows(ArrayIndexOutOfBoundsException.class,
            () -> fp.fastpath("loread", readArgs, small, 5, data.length),
            "off + len beyond the buffer must be rejected before the request is sent");
        assertThrows(ArrayIndexOutOfBoundsException.class,
            () -> fp.fastpath("loread", readArgs, small, -1, 4),
            "a negative offset must be rejected");
        assertArrayEquals(new byte[10], small, "a rejected call must not write to the buffer");

        // No request went out, so the descriptor is still at the start of the object
        assertEquals(data.length, fp.fastpath("loread", readArgs, new byte[data.length], 0,
            data.length), "the connection and the descriptor must be unaffected");
      } finally {
        lom.delete(loId);
        con.commit();
      }
    }
  }

  /**
   * Verifies that {@link LargeObject#read(byte[], int, int)} still serves a read whose requested
   * length exceeds the room left in the destination array, as long as the object has few enough
   * bytes left to fit.
   *
   * <p>Before the buffer was passed down, the method fetched the chunk and then copied
   * {@code min(len, fetched)} bytes, so asking for more than the array holds worked whenever the
   * object was short enough. Callers rely on that to say "read whatever is left".</p>
   */
  @Test
  void readAcceptsLengthBeyondTheRoomLeftWhenTheObjectIsShort() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      con.setAutoCommit(false);
      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      try {
        byte[] data = new byte[64];
        new Random(13).nextBytes(data);
        try (LargeObject lo = lom.open(loId, LargeObjectManager.WRITE)) {
          lo.write(data);
        }

        // off + len is past the end of the array in every case below; what differs is how many
        // bytes the object still has, which is what decides whether the data fits
        int[][] cases = {
            // {seek to, array length, offset, requested length, expected bytes read}
            {61, 10, 5, 10, 3},   // 3 bytes left, 5 of room: fits
            {59, 10, 5, 10, 5},   // 5 bytes left, 5 of room: fits exactly
            {58, 10, 5, 10, 5},   // 6 bytes left, 5 of room: one too many, so it must not fit
            {0, 64, 0, 128, 64},  // the whole object, asked for twice its size
            {64, 10, 5, 10, 0},   // at the end of the object
        };
        for (int[] c : cases) {
          try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
            lo.seek(c[0]);
            byte[] buf = new byte[c[1]];
            String label = "seek=" + c[0] + " buf=" + c[1] + " off=" + c[2] + " len=" + c[3];
            int room = c[1] - c[2];
            int available = data.length - c[0];
            if (available > room) {
              assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, c[2], c[3]),
                  label + ": more bytes left than room, so the call must fail");
              continue;
            }
            assertEquals(c[4], lo.read(buf, c[2], c[3]), label);
            assertArrayEquals(Arrays.copyOfRange(data, c[0], c[0] + c[4]),
                Arrays.copyOfRange(buf, c[2], c[2] + c[4]), label + ": bytes read");
          }
        }

        // The data does not fit: the object has 64 bytes left and the array has room for 5
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          byte[] buf = new byte[10];
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, 5, 64),
              "a result larger than the room left must be reported, not stored");
        }

        // The reply is bounded by what the caller asked for, not by the room in the array:
        // a read of 4 bytes into a 64-byte array must leave byte 4 onwards alone
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          byte[] buf = new byte[64];
          Arrays.fill(buf, (byte) 0x7F);
          assertEquals(4, lo.read(buf, 0, 4), "a short request reads only what was asked for");
          byte[] expected = new byte[64];
          Arrays.fill(expected, (byte) 0x7F);
          System.arraycopy(data, 0, expected, 0, 4);
          assertArrayEquals(expected, buf, "only the requested bytes may be written");
        }

        // Arguments that describe no range at all are still rejected before the request is sent
        try (LargeObject lo = lom.open(loId, LargeObjectManager.READ)) {
          byte[] buf = new byte[10];
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, -1, 4),
              "a negative offset must be rejected");
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, 0, -1),
              "a negative length must be rejected");
          assertThrows(ArrayIndexOutOfBoundsException.class, () -> lo.read(buf, 11, 4),
              "an offset past the end of the array must be rejected");
          assertEquals(0, lo.tell(), "a rejected read must not consume from the object");
        }
      } finally {
        lom.delete(loId);
        con.commit();
      }
    }
  }

  @Test
  void closedLargeObjectThrowsException() throws Exception {
    try (PgConnection con = (PgConnection) TestUtil.openDB()) {
      assumeTrue(TestUtil.haveMinimumServerVersion(con, ServerVersion.v9_0));
      con.setAutoCommit(false);

      LargeObjectManager lom = con.getLargeObjectAPI();
      long loId = lom.createLO();
      LargeObject lo = lom.open(loId, LargeObjectManager.WRITE);

      // Close the large object
      lo.close();

      // Now try to use methods on the closed object - they should all throw PSQLException
      try {
        lo.read(10);
        fail("Expected PSQLException when calling read() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.write(new byte[]{1, 2, 3});
        fail("Expected PSQLException when calling write() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.seek(0);
        fail("Expected PSQLException when calling seek() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.tell();
        fail("Expected PSQLException when calling tell() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.size();
        fail("Expected PSQLException when calling size() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.truncate(0);
        fail("Expected PSQLException when calling truncate() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.getInputStream();
        fail("Expected PSQLException when calling getInputStream() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      try {
        lo.getOutputStream();
        fail("Expected PSQLException when calling getOutputStream() on closed LargeObject");
      } catch (PSQLException e) {
        assertEquals(PSQLState.OBJECT_NOT_IN_STATE.getState(), e.getSQLState());
      }

      // Clean up
      lom.delete(loId);
      con.commit();
    }
  }
}
