package one.edee.darwin.storage;

import one.edee.darwin.model.LockState;

import java.time.LocalDateTime;

/**
 * Interface for storing lock information for {@link one.edee.darwin.locker.Locker} class.
 *
 * @author Jan Novotný, FG Forrest a.s. (c) 2007
 */
public interface LockStorage {

	/**
	 * Returns current database time, that is shared among nodes.
	 */
	LocalDateTime getCurrentDatabaseTime();

	/**
	 * Removes all locks of the given instance, e.g. the locks left behind by its previous run. On MySQL the default
	 * database storage compares the instance identifier under the collation of the `unlockKey` column, which is
	 * case-insensitive by default.
	 * @param instanceId instance part of the unlock keys including the leading delimiter, i.e. everything from the
	 *                   first `_` of the key on; locks of other instances are kept even when their identifier
	 *                   ends with this one
	 * @return the number of removed locks
	 */
	int releaseProcessesForInstance(String instanceId);

	/**
	 * Method returns data about existing / nonexistent lock.
	 */
	LockState getProcessLock(String processName, LocalDateTime currentDate);

	/**
	 * Method stores lock.
	 * @param processName name of the process we want to lock
	 * @param until date until lock should be kept providing no one has unlock it by then
	 * @param unlockKey unlock key to be stored with lock
	 */
	LockState createLock(String processName, LocalDateTime until, String unlockKey);

	/**
	 * Method releases lock.
	 * @param processName name of the process we want to unlock
	 * @param unlockKey exact owner key, or null to remove only an expired lease
	 * @throws IllegalStateException when unlockKey is not null and no lock owned by it was found
	 */
	LockState releaseProcess(String processName, String unlockKey) throws IllegalStateException;

	/**
	 * Atomically renews only a still-valid lease belonging to the supplied owner key.
	 * Returns AVAILABLE when ownership expired, disappeared or changed.
	 */
	LockState renewLease(String processName, String unlockKey, LocalDateTime until);

}
