package one.edee.darwin.integrate;

import one.edee.darwin.Darwin;
import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.model.Platform;
import one.edee.darwin.storage.DarwinStorage;
import one.edee.darwin.storage.StorageUpdater;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static one.edee.darwin.utils.DarwinTestHelper.assertPatchFinishedInDb;
import static one.edee.darwin.utils.DarwinTestHelper.assertPatchNotFinishedInDb;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every application runs Darwin on every start. When the database already contains all patches of the component the
 * run must not take the cluster lock (an insert, a delete and their commits per component), but a patch that appears
 * later must still be applied under the lock.
 */
public abstract class IntegrationTestUpToDateStorageSkipsLock extends AbstractClusterLockComponentTest {
	private static final String LAST_PATCH = "patch_2.0.sql";
	private static final String VERSION_BEFORE_LAST_PATCH = "1.0";

	@Test
	public void shouldNotLockUpToDateStorageButApplyNewPatchUnderLock() {
		final CountingLocker locker = installComponent();
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(true), locker);
		assertPatchNotFinishedInDb(node.getDarwinStorage(), patch(node, LATE_PATCH));

		node.evolve();

		assertTrue(locker.leases.get() > 0, "A new patch must be applied under the lock");
		assertPatchFinishedInDb(node.getDarwinStorage(), patch(node, LATE_PATCH));
	}

	@Test
	public void shouldInstallComponentUnderLock() {
		final CountingLocker locker = initLocker(new CountingLocker(), UnaryOperator.identity());
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(false), locker);

		node.evolve();

		assertTrue(locker.leases.get() > 0, "A component without stored version must be installed under the lock");
		assertPatchFinishedInDb(node.getDarwinStorage(), patch(node, LAST_PATCH));
	}

	@Test
	public void shouldTakeLockWhenPatchIsRecordedButNotFinished() {
		final CountingLocker locker = installComponent();
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(false), locker);
		// the state another node leaves behind while it is still applying the patch
		markUnfinished("patchName = '" + LAST_PATCH + "'");
		assertPatchNotFinishedInDb(node.getDarwinStorage(), patch(node, LAST_PATCH));

		node.evolve();

		assertTrue(locker.leases.get() > 0, "An unfinished patch must be completed under the lock");
		assertPatchFinishedInDb(node.getDarwinStorage(), patch(node, LAST_PATCH));
	}

	@Test
	public void shouldTakeLockWhenNoPatchIsRecordedForComponent() {
		final CountingLocker locker = installComponent();
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(false), locker);
		// a stored version without any patch record is what a component installed by an older Darwin looks like
		getJdbcTemplate().update("DELETE FROM DARWIN_SQL WHERE patchId IN (SELECT id FROM DARWIN_PATCH WHERE componentName = ?)", COMPONENT);
		assertTrue(getJdbcTemplate().update("DELETE FROM DARWIN_PATCH WHERE componentName = ?", COMPONENT) > 0, "Test setup must find the patch records");
		final DarwinStorage darwinStorage = node.getDarwinStorage();
		assertTrue(darwinStorage.getFinishedPatchNames(COMPONENT, node.getStorageChecker().getPlatform()).isEmpty());

		node.evolve();

		assertTrue(locker.leases.get() > 0, "A component without patch records must be handled under the lock");
		assertFalse(darwinStorage.getFinishedPatchNames(COMPONENT, node.getStorageChecker().getPlatform()).isEmpty());
	}

	@Test
	public void shouldCountOnlyFinishedPatchesOfComponentAndPlatform() {
		final CountingLocker locker = installComponent();
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(false), locker);
		final DarwinStorage darwinStorage = node.getDarwinStorage();
		final Platform platform = node.getStorageChecker().getPlatform();
		final Platform otherPlatform = platform == Platform.H2 ? Platform.MYSQL : Platform.H2;
		markUnfinished("patchName = '" + LAST_PATCH + "'");
		// the same patch finished on another platform and by another component
		darwinStorage.markPatchAsFinished(darwinStorage.insertPatchToDatabase(LAST_PATCH, COMPONENT, LocalDateTime.now(), otherPlatform));
		darwinStorage.markPatchAsFinished(darwinStorage.insertPatchToDatabase(LAST_PATCH, "otherComponent", LocalDateTime.now(), platform));

		assertEquals(Collections.singleton("create.sql"), darwinStorage.getFinishedPatchNames(COMPONENT, platform));
	}

	@Test
	public void shouldIgnorePatchesAboveCurrentVersion() {
		final CountingLocker locker = installComponent();
		// patches newer than the deployed version (e.g. a node of the previous release during a rolling deploy)
		// are none of its business and must not force the lock
		markUnfinished("patchName = '" + LAST_PATCH + "'");

		componentDarwin(VERSION_BEFORE_LAST_PATCH, componentResources(true), locker).evolve();

		assertEquals(0, locker.leases.get(), "Patches above the current version must not force the lock");
	}

	@Test
	public void shouldNotLockWhenCurrentVersionIsBelowStoredVersion() {
		final CountingLocker locker = installComponent();

		// a rollback to an older release
		componentDarwin(VERSION_BEFORE_LAST_PATCH, componentResources(false), locker).evolve();

		assertEquals(0, locker.leases.get(), "Rollback to an older version over an up-to-date storage must not take the lock");
	}

	@Test
	public void shouldWaitForPatchAppliedConcurrentlyByAnotherNode() throws Exception {
		final CountingLocker locker = installComponent();
		final Darwin nodeA = componentDarwin(CURRENT_VERSION, componentResources(true), locker);
		final Darwin nodeB = componentDarwin(CURRENT_VERSION, componentResources(true), locker);

		// node A stops in the middle of the new patch: its lock is taken, its patch transaction is open
		final CountDownLatch nodeAInsidePatch = new CountDownLatch(1);
		final CountDownLatch nodeAMayContinue = new CountDownLatch(1);
		final StorageUpdater delegate = nodeA.getStorageUpdater();
		nodeA.setStorageUpdater((resourcePath, componentName, darwinStorage, storageChecker) -> {
			if (resourcePath.contains(LATE_PATCH)) {
				nodeAInsidePatch.countDown();
				awaitOrFail(nodeAMayContinue, "node A was never released");
			}
			delegate.executeScript(resourcePath, componentName, darwinStorage, storageChecker);
		});

		final ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			final Future<?> nodeAFinished = executor.submit(nodeA::evolve);
			awaitOrFail(nodeAInsidePatch, "node A never started the patch");
			final int leasesOfNodeA = locker.leases.get();

			// node B starts while A is still applying the patch - it must not consider the storage up to date
			final Future<?> nodeBFinished = executor.submit(nodeB::evolve);
			final long deadline = System.currentTimeMillis() + 30_000;
			while (locker.leases.get() == leasesOfNodeA && !nodeBFinished.isDone() && System.currentTimeMillis() < deadline) {
				Thread.sleep(50);
			}
			assertFalse(nodeBFinished.isDone(), "Node B must not finish while node A is still applying the patch");
			assertTrue(locker.leases.get() > leasesOfNodeA, "Node B must try to take the lock instead of skipping");

			nodeAMayContinue.countDown();
			nodeAFinished.get(2, TimeUnit.MINUTES);
			nodeBFinished.get(2, TimeUnit.MINUTES);
		} finally {
			nodeAMayContinue.countDown();
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(1, TimeUnit.MINUTES), "The nodes must stop before the tables are dropped");
		}

		assertPatchFinishedInDb(nodeA.getDarwinStorage(), patch(nodeA, LATE_PATCH));
	}

	/**
	 * Installs the component and returns the locker of a node starting over the installed component - the start must
	 * not take the lock.
	 */
	private CountingLocker installComponent() {
		componentDarwin(CURRENT_VERSION, componentResources(false), initLocker(new Locker(), UnaryOperator.identity())).evolve();
		final CountingLocker locker = initLocker(new CountingLocker(), UnaryOperator.identity());
		componentDarwin(CURRENT_VERSION, componentResources(false), locker).evolve();
		assertEquals(0, locker.leases.get(), "Up-to-date storage must not take the lock");
		return locker;
	}

	private void markUnfinished(String patchCondition) {
		final int updated = getJdbcTemplate().update(
			"UPDATE DARWIN_PATCH SET finishedOn = NULL WHERE componentName = ? AND " + patchCondition, COMPONENT
		);
		assertTrue(updated > 0, "Test setup must find the patch records");
	}

	private static void awaitOrFail(CountDownLatch latch, String message) {
		try {
			assertTrue(latch.await(1, TimeUnit.MINUTES), message);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(message, e);
		}
	}

	private static class CountingLocker extends Locker {
		private final AtomicInteger leases = new AtomicInteger();

		@Override
		public String leaseProcess(String processName, LocalDateTime until, int waitForLockInMilliseconds) throws ProcessIsLockedException {
			leases.incrementAndGet();
			return super.leaseProcess(processName, until, waitForLockInMilliseconds);
		}
	}

}
