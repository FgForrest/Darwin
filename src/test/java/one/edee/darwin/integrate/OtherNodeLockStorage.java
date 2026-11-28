package one.edee.darwin.integrate;

import one.edee.darwin.model.LockState;
import one.edee.darwin.storage.LockStorage;

import java.time.LocalDateTime;

/**
 * Lock storage that lets the work of another node happen once, right before this node first checks the lock or
 * first creates it - the moments at which a node waiting for the lock meets the results of the node holding it.
 */
class OtherNodeLockStorage implements LockStorage {
	private final LockStorage delegate;
	private final boolean beforeCheck;
	private Runnable otherNode;

	private OtherNodeLockStorage(LockStorage delegate, boolean beforeCheck, Runnable otherNode) {
		this.delegate = delegate;
		this.beforeCheck = beforeCheck;
		this.otherNode = otherNode;
	}

	/**
	 * The other node works while this node waits for the lock - before this node first checks it.
	 */
	static OtherNodeLockStorage beforeFirstCheck(LockStorage delegate, Runnable otherNode) {
		return new OtherNodeLockStorage(delegate, true, otherNode);
	}

	/**
	 * The other node finishes and releases the lock right before this node gets it.
	 */
	static OtherNodeLockStorage beforeFirstLock(LockStorage delegate, Runnable otherNode) {
		return new OtherNodeLockStorage(delegate, false, otherNode);
	}

	@Override
	public LocalDateTime getCurrentDatabaseTime() {
		return delegate.getCurrentDatabaseTime();
	}

	@Override
	public int releaseProcessesForInstance(String instanceId) {
		return delegate.releaseProcessesForInstance(instanceId);
	}

	@Override
	public LockState getProcessLock(String processName, LocalDateTime currentDate) {
		if (beforeCheck) {
			runOtherNode();
		}
		return delegate.getProcessLock(processName, currentDate);
	}

	@Override
	public LockState createLock(String processName, LocalDateTime until, String unlockKey) {
		if (!beforeCheck) {
			runOtherNode();
		}
		return delegate.createLock(processName, until, unlockKey);
	}

	@Override
	public LockState releaseProcess(String processName, String unlockKey) {
		return delegate.releaseProcess(processName, unlockKey);
	}

	@Override
	public LockState renewLease(String processName, String unlockKey, LocalDateTime until) {
		return delegate.renewLease(processName, unlockKey, until);
	}

	/**
	 * Returns true when the other node has done its work.
	 */
	boolean hasOtherNodeWorked() {
		return otherNode == null;
	}

	private void runOtherNode() {
		if (otherNode != null) {
			final Runnable work = otherNode;
			otherNode = null;
			work.run();
		}
	}

}
