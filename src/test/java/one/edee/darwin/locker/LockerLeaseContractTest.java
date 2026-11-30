package one.edee.darwin.locker;

import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.model.LockState;
import one.edee.darwin.storage.LockStorage;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.support.GenericApplicationContext;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Regression coverage for clock normalization, owner identities and fail-fast renewal. */
class LockerLeaseContractTest {
    @Test
    void normalizesJvmDeadlineExactlyOnceInBothClockDirections() throws Exception {
        for (int offset : new int[]{-120, 120}) {
            try (GenericApplicationContext context = context("test-instance")) {
                RecordingStorage storage = new RecordingStorage(offset);
                Locker locker = locker(storage, context);
                LocalDateTime before = LocalDateTime.now();
                String key = locker.leaseProcess("clock", before.plusSeconds(60));
                assertEquals(key, UUID.fromString(key).toString());
                assertFalse(storage.deadline.isBefore(before.plusSeconds(offset + 59)));
                assertFalse(storage.deadline.isAfter(LocalDateTime.now().plusSeconds(offset + 61)));
            }
        }
    }

    @Test
    void lostLeaseIsAttemptedOnceDespiteConfiguredRetries() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.setRetryTimes(20);
            locker.setDefaultRetryWaitTime(3000);
            assertTimeout(Duration.ofSeconds(1), () -> assertThrows(ProcessIsLockedException.class,
                () -> locker.renewLease("lost", "old", LocalDateTime.now().plusMinutes(1))));
            assertEquals(1, storage.renewals);
        }
    }

    @Test
    void scheduledSingleRenewalDoesNotRetryOrWrapStorageFailure() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            storage.failure = new IllegalStateException("database unavailable");
            Locker locker = locker(storage, context);
            locker.setRetryTimes(20);
            locker.setDefaultRetryWaitTime(3000);
            assertTimeout(Duration.ofSeconds(1), () -> assertSame(storage.failure,
                assertThrows(IllegalStateException.class,
                    () -> locker.renewLeaseOnce("lost", "old", LocalDateTime.now().plusMinutes(1)))));
            assertEquals(1, storage.renewals);
        }
    }

    @Test
    void lostLeaseIsNotRetriedBySingleRenewalEither() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.setRetryTimes(20);
            locker.setDefaultRetryWaitTime(3000);
            assertTimeout(Duration.ofSeconds(1), () -> assertThrows(ProcessIsLockedException.class,
                () -> locker.renewLeaseOnce("lost", "old", LocalDateTime.now().plusMinutes(1))));
            assertEquals(1, storage.renewals);
        }
    }

    @Test
    void disabledLockerFailsBeforeRenewalRetries() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.afterPropertiesSet(); // no data source: skipIfDataSourceNotPresent switches it off
            locker.setRetryTimes(3);
            locker.setDefaultRetryWaitTime(600);
            assertTimeout(Duration.ofSeconds(1), () -> assertThrows(IllegalStateException.class,
                () -> locker.renewLease("disabled", "key", LocalDateTime.now().plusMinutes(1))));
            assertEquals(0, storage.renewals);
        }
    }

    @Test
    void publicRenewalStillRetriesTransientStorageFailure() throws Exception {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            storage.failure = new IllegalStateException("connection reset");
            storage.failuresLeft = 1;
            storage.renewResult = LockState.LEASED;
            Locker locker = locker(storage, context);
            locker.setRetryTimes(3);
            locker.setDefaultRetryWaitTime(10);
            locker.renewLease("page-loop", "key", LocalDateTime.now().plusMinutes(1));
            assertEquals(2, storage.renewals);
        }
    }

    @Test
    void oversizedInstanceIdentityIsRejectedBeforeInsert() {
        String oversized = String.join("", java.util.Collections.nCopies(255, "x"));
        try (GenericApplicationContext context = context(oversized)) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            assertThrows(IllegalArgumentException.class,
                () -> locker.leaseProcess("too-long", LocalDateTime.now().plusMinutes(1)));
            assertEquals(0, storage.creations);
        }
    }

    @Test
    void oversizedInstanceIdentityIsNotRetriedWhileWaitingForLock() {
        String oversized = String.join("", java.util.Collections.nCopies(255, "x"));
        try (GenericApplicationContext context = context(oversized)) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.setRetryTimes(20);
            // a configuration error is deterministic - waiting 20 x 3 s for it is pointless
            assertTimeout(Duration.ofSeconds(1), () -> assertThrows(IllegalArgumentException.class,
                () -> locker.leaseProcess("too-long", LocalDateTime.now().plusMinutes(1), 3000)));
            assertEquals(0, storage.creations);
        }
    }

    @Test
    void restorerToleratesOneMissedRenewalBeforeLeaseExpires() throws Exception {
        long[] schedule = new long[2];
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
                schedule[0] = unit.toMillis(initialDelay);
                schedule[1] = unit.toMillis(period);
                return super.scheduleAtFixedRate(command, 1, 1, TimeUnit.HOURS);
            }
        };
        try (GenericApplicationContext context = context("test-instance")) {
            context.getBeanFactory().registerSingleton("scheduler", executor);
            Locker locker = locker(new RecordingStorage(0), context);
            long lease = 60_000;
            locker.leaseProcess("scheduled", LocalDateTime.now().plusNanos(lease * 1_000_000), () -> false);
            // a renewal failing transiently must be retried by the next check while the last lease is still valid
            assertTrue(schedule[0] > 0 && schedule[0] <= lease / 2, "first renewal at " + schedule[0]);
            assertTrue(schedule[1] > 0 && 2 * schedule[1] < lease - 15_000, "renewal period " + schedule[1]);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void lockIsReleasedWhenItsRenewalCannotBeScheduled() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        executor.shutdown();
        try (GenericApplicationContext context = context("test-instance")) {
            context.getBeanFactory().registerSingleton("scheduler", executor);
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            assertThrows(RejectedExecutionException.class,
                () -> locker.leaseProcess("unscheduled", LocalDateTime.now().plusHours(1), () -> false));
            // the caller gets no unlock key, so nobody could release the lock before it expires in an hour
            assertEquals(1, storage.creations);
            assertEquals(storage.createdKey, storage.releasedKey, "The acquired lock must be released");
            assertTrue(locker.getProcessMap().isEmpty(), "The restorer must not stay registered");
        }
    }

    @Test
    void lockIsReleasedWhenItsRenewalCannotBeScheduledWhileWaitingForTheLock() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        executor.shutdown();
        try (GenericApplicationContext context = context("test-instance")) {
            context.getBeanFactory().registerSingleton("scheduler", executor);
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            assertThrows(RejectedExecutionException.class,
                () -> locker.leaseProcess("unscheduled", LocalDateTime.now().plusHours(1), 100, () -> false));
            assertEquals(1, storage.creations);
            assertEquals(storage.createdKey, storage.releasedKey, "The acquired lock must be released");
            assertTrue(locker.getProcessMap().isEmpty(), "The restorer must not stay registered");
        }
    }

    @Test
    void releaseFailureDoesNotHideTheSchedulingFailure() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        executor.shutdown();
        try (GenericApplicationContext context = context("test-instance")) {
            context.getBeanFactory().registerSingleton("scheduler", executor);
            RecordingStorage storage = new RecordingStorage(0);
            storage.releaseFailure = new IllegalStateException("database unavailable");
            Locker locker = locker(storage, context);
            RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                () -> locker.leaseProcess("unscheduled", LocalDateTime.now().plusHours(1), () -> false));
            assertArrayEquals(new Throwable[]{storage.releaseFailure}, thrown.getSuppressed());
        }
    }

    @Test
    void missingSchedulerIsReportedBeforeTheLockIsAcquired() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            assertThrows(IllegalArgumentException.class,
                () -> locker.leaseProcess("unscheduled", LocalDateTime.now().plusHours(1), () -> false));
            assertThrows(IllegalArgumentException.class,
                () -> locker.leaseProcess("unscheduled", LocalDateTime.now().plusHours(1), 100, () -> false));
            assertEquals(0, storage.creations, "A configuration error must not leave a lock behind");
            assertTrue(locker.getProcessMap().isEmpty());
        }
    }

    @Test
    void disabledLockerIsReportedBeforeTheMissingScheduler() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.afterPropertiesSet(); // no data source: skipIfDataSourceNotPresent switches it off
            assertThrows(IllegalStateException.class,
                () -> locker.leaseProcess("disabled", LocalDateTime.now().plusHours(1), () -> false));
            assertThrows(IllegalStateException.class,
                () -> locker.leaseProcess("disabled", LocalDateTime.now().plusHours(1), 10, () -> false));
            assertEquals(0, storage.creations);
        }
    }

    @Test
    void leaseWithoutRestorerDoesNotRequireAScheduler() throws Exception {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            Locker locker = locker(storage, context);
            locker.leaseProcess("plain", LocalDateTime.now().plusHours(1), (LockRestorer) null);
            assertEquals(1, storage.creations);
            assertTrue(locker.getProcessMap().isEmpty());
        }
    }

    @Test
    void deadlockedAcquisitionIsRepeatedSoThatTheUniqueConstraintDecides() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            // MySQL may roll back one of two simultaneous inserts of the same process as a deadlock; the repeated
            // insert then meets the committed lock of the other node
            storage.createFailures.add(new DeadlockLoserDataAccessException("Deadlock found when trying to get lock", null));
            storage.createFailures.add(new DuplicateKeyException("Duplicate entry for key CNUN_DARWIN_LOCK"));
            Locker locker = locker(storage, context);
            assertThrows(ProcessIsLockedException.class,
                () -> locker.leaseProcess("contended", LocalDateTime.now().plusMinutes(1)));
            assertEquals(0, storage.creations);
            assertEquals(2, storage.attemptedKeys.size());
            assertEquals(storage.attemptedKeys.get(0), storage.attemptedKeys.get(1), "The same lock must be repeated");
        }
    }

    @Test
    void secondDeadlockReachesTheCaller() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            DeadlockLoserDataAccessException second = new DeadlockLoserDataAccessException("Deadlock again", null);
            storage.createFailures.add(new DeadlockLoserDataAccessException("Deadlock found when trying to get lock", null));
            storage.createFailures.add(second);
            Locker locker = locker(storage, context);
            // the insert is repeated only once
            assertSame(second, assertThrows(DeadlockLoserDataAccessException.class,
                () -> locker.leaseProcess("contended", LocalDateTime.now().plusMinutes(1))));
            assertEquals(2, storage.attemptedKeys.size());
        }
    }

    @Test
    void deadlockedAcquisitionSucceedsWhenTheOtherInsertRolledBack() throws Exception {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            storage.createFailures.add(new DeadlockLoserDataAccessException("Deadlock found when trying to get lock", null));
            Locker locker = locker(storage, context);
            String key = locker.leaseProcess("contended", LocalDateTime.now().plusMinutes(1));
            assertEquals(1, storage.creations);
            assertEquals(storage.createdKey, key + "_test-instance");
        }
    }

    @Test
    void lockWaitTimeoutIsNotReportedAsLockedProcess() {
        try (GenericApplicationContext context = context("test-instance")) {
            RecordingStorage storage = new RecordingStorage(0);
            // an unrelated transaction holding the index range proves nothing about another owner of the process
            CannotAcquireLockException timeout = new CannotAcquireLockException("Lock wait timeout exceeded");
            storage.createFailures.add(timeout);
            Locker locker = locker(storage, context);
            assertSame(timeout, assertThrows(CannotAcquireLockException.class,
                () -> locker.leaseProcess("contended", LocalDateTime.now().plusMinutes(1))));
            assertEquals(1, storage.attemptedKeys.size(), "A lock wait timeout must not be repeated");
        }
    }

    private static GenericApplicationContext context(String instance) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.getBeanFactory().registerSingleton("instanceIdProvider", (InstanceIdProvider) () -> instance);
        context.refresh();
        return context;
    }

    private static Locker locker(RecordingStorage storage, GenericApplicationContext context) {
        Locker locker = new Locker();
        locker.setApplicationContext(context);
        locker.setLockStorage(storage);
        return locker;
    }

    private static class RecordingStorage implements LockStorage {
        private final int offset;
        private LocalDateTime deadline;
        private int renewals;
        private int creations;
        private String createdKey;
        private String releasedKey;
        private RuntimeException failure;
        private RuntimeException releaseFailure;
        private final java.util.Deque<RuntimeException> createFailures = new java.util.ArrayDeque<>();
        private final java.util.List<String> attemptedKeys = new java.util.ArrayList<>();
        private int failuresLeft = Integer.MAX_VALUE;
        private LockState renewResult = LockState.AVAILABLE;

        RecordingStorage(int offset) { this.offset = offset; }
        @Override public LocalDateTime getCurrentDatabaseTime() { return LocalDateTime.now().plusSeconds(offset); }
        @Override public int releaseProcessesForInstance(String instance) { return 0; }
        @Override public LockState getProcessLock(String name, LocalDateTime now) { return LockState.AVAILABLE; }
        @Override public LockState createLock(String name, LocalDateTime until, String key) {
            attemptedKeys.add(key);
            if (!createFailures.isEmpty()) {
                throw createFailures.poll();
            }
            creations++;
            createdKey = key;
            deadline = until;
            return LockState.LEASED;
        }
        @Override public LockState releaseProcess(String name, String key) {
            releasedKey = key;
            if (releaseFailure != null) {
                throw releaseFailure;
            }
            return LockState.AVAILABLE;
        }
        @Override public LockState renewLease(String name, String key, LocalDateTime until) {
            renewals++;
            if (failure != null && failuresLeft > 0) {
                failuresLeft--;
                throw failure;
            }
            return renewResult;
        }
    }
}
