package one.edee.darwin.integrate;

import one.edee.darwin.Darwin;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.model.version.VersionComparator;
import one.edee.darwin.model.version.VersionDescriptor;
import one.edee.darwin.storage.DarwinStorage;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static one.edee.darwin.utils.DarwinTestHelper.assertPatchFinishedInDb;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nodes starting at the same time read the stored version of a component before they compete for the cluster lock.
 * The node that gets the lock last must continue from the version the others stored while it was waiting, not from
 * the one it read before - otherwise it overwrites a newer stored version with an older one.
 */
public abstract class IntegrationTestStoredVersionReadUnderLock extends AbstractClusterLockComponentTest {
	/** The late patch lies between the version read before the lock and the version stored meanwhile. */
	private static final String VERSION_READ_BEFORE_LOCK = "3.5";
	private static final String VERSION_STORED_BY_OTHER_NODE = "9.0";

	@Test
	public void shouldKeepVersionStoredByAnotherNodeWhileWaitingForLock() {
		final Darwin installation = componentDarwin(CURRENT_VERSION, componentResources(false), initLocker(new Locker(), UnaryOperator.identity()));
		installation.evolve();
		final DarwinStorage darwinStorage = installation.getDarwinStorage();
		// this node reads an older version and brings a patch the database does not know yet
		darwinStorage.updateVersionDescriptorForComponent(COMPONENT, VERSION_READ_BEFORE_LOCK);

		// another node stores a newer version and releases the lock right before this node gets it
		final AtomicReference<OtherNodeLockStorage> lockStorage = new AtomicReference<>();
		final Locker locker = initLocker(new Locker(), delegate -> {
			lockStorage.set(OtherNodeLockStorage.beforeFirstLock(
				delegate, () -> darwinStorage.updateVersionDescriptorForComponent(COMPONENT, VERSION_STORED_BY_OTHER_NODE)
			));
			return lockStorage.get();
		});
		final Darwin node = componentDarwin(CURRENT_VERSION, componentResources(true), locker);

		node.evolve();

		assertTrue(lockStorage.get().hasOtherNodeWorked(), "The other node must finish before this node gets the lock");
		assertPatchFinishedInDb(darwinStorage, patch(node, LATE_PATCH));
		assertEquals(
			0,
			new VersionComparator().compare(
				new VersionDescriptor(VERSION_STORED_BY_OTHER_NODE), darwinStorage.getVersionDescriptorForComponent(COMPONENT)
			),
			"The version stored by the other node must not be overwritten with the one read before the lock, but is " +
				darwinStorage.getVersionDescriptorForComponent(COMPONENT)
		);
	}

}
