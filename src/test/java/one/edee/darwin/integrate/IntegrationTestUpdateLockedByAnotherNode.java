package one.edee.darwin.integrate;

import one.edee.darwin.Darwin;
import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.storage.DarwinStorage;
import one.edee.darwin.storage.LockStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static one.edee.darwin.utils.DarwinTestHelper.assertPatchFinishedInDb;
import static one.edee.darwin.utils.DarwinTestHelper.assertPatchNotFinishedInDb;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node that does not get the update lock, because another node keeps it, must not start on a database structure
 * that is not up to date - unless the other node has finished the same update in the meantime.
 */
public abstract class IntegrationTestUpdateLockedByAnotherNode extends AbstractClusterLockComponentTest {
	private DarwinStorage darwinStorage;

	@BeforeEach
	public void installComponentAndLockIt() throws ProcessIsLockedException {
		final Locker otherNodeLocker = initLocker(new Locker(), UnaryOperator.identity());
		final Darwin installation = componentDarwin(CURRENT_VERSION, componentResources(false), otherNodeLocker);
		installation.evolve();
		darwinStorage = installation.getDarwinStorage();
		// another node holds the update lock of the component
		otherNodeLocker.leaseProcess(PROCESS_NAME, LocalDateTime.now().plusMinutes(10));
	}

	@Test
	public void shouldFailWhenAnotherNodeKeepsLockAndStorageIsNotUpToDate() {
		// this node brings a patch the database does not know yet
		final Darwin node = nodeWaitingShortly(UnaryOperator.identity());

		final IllegalStateException ex = assertThrows(
			IllegalStateException.class, node::evolve,
			"The node must not start on a database structure that is not up to date"
		);

		assertInstanceOf(ProcessIsLockedException.class, ex.getCause(), "The failure must be caused by the lock");
		assertPatchNotFinishedInDb(darwinStorage, patch(node, LATE_PATCH));
	}

	@Test
	public void shouldStartWhenAnotherNodeFinishesUpdateWhileKeepingLock() {
		final AtomicReference<OtherNodeLockStorage> lockStorage = new AtomicReference<>();
		final AtomicReference<Darwin> node = new AtomicReference<>();
		// the other node applies the late patch while this node waits for the lock
		node.set(nodeWaitingShortly(delegate -> {
			lockStorage.set(OtherNodeLockStorage.beforeFirstCheck(delegate, () -> darwinStorage.markPatchAsFinished(
				darwinStorage.insertPatchToDatabase(
					LATE_PATCH, COMPONENT, LocalDateTime.now(), node.get().getStorageChecker().getPlatform()
				)
			)));
			return lockStorage.get();
		}));

		node.get().evolve();

		assertTrue(lockStorage.get().hasOtherNodeWorked(), "The other node must finish while this node waits for the lock");
		assertPatchFinishedInDb(darwinStorage, patch(node.get(), LATE_PATCH));
	}

	/**
	 * Returns a node bringing the late patch, which waits for the lock only shortly - the lock is never released.
	 */
	private Darwin nodeWaitingShortly(UnaryOperator<LockStorage> lockStorageDecorator) {
		final Locker locker = new Locker();
		locker.setRetryTimes(1);
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(true), initLocker(locker, lockStorageDecorator));
		node.setWaitForLockInMilliseconds(1);
		return node;
	}

}
