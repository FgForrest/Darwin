package one.edee.darwin.locker;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.apachecommons.CommonsLog;
import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.locker.internal.CheckLockTimerTask;
import one.edee.darwin.model.LockState;
import one.edee.darwin.resources.DefaultResourceAccessor;
import one.edee.darwin.resources.ResourceAccessor;
import one.edee.darwin.storage.DefaultDatabaseLockStorage;
import one.edee.darwin.storage.LockStorage;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.core.io.ResourceLoader;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import javax.sql.DataSource;
import java.util.UUID;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * # Process synchronization in a cluster using shared RDBMS
 * <p>
 * The Locker class has been created for the needs of Darwin, but you can use it in your application as well. Locker will
 * ensure that your processes that are not written for concurrent execution are executed one at a time eve in cluster
 * environment with multiple JVMs. The single prerequisite is a shared relational database that is accessible from all the
 * nodes.
 * <p>
 * Locker provides the following main methods:
 * <p>
 * - `String leaseProcess (String processName, Date until) throws ProcessIsLockedException`
 * - `void renewLease (String processName, String unlockKey, Date until) throws ProcessIsLockedException`
 * - `void releaseProcess (String processName, String unlockKey)`
 * <p>
 * The first method will get the lock for your process, the second method will release the lock. Locker will not allow
 * acquiring two locks to the process with the same name. However, the whole principle is based on the form of leasing -
 * the lock is only borrowed for the specified period (`until` argument). This leasing mechanism addresses the problem
 * of unexpected application termination when the locks are not released at all. In such situation processes can recover
 * automatically after the application restart one the lock lease period expires.
 * <p>
 * It's recommended to specify the `until` argument to a moment that to process is certainly finished. The better yet
 * to add a considerable reserve time so that the process won't exceed leased time. When process contains an inner loop for
 * paged records processing, it's recommended to prolong lease by calling `renewLease` method after each page has been
 * processed.
 * <p>
 * At the end the process is expected to return acquired lock by passing random key acquired during lease process. For
 * returning the key use `releaseProcess` method.
 * <p>
 * ## Recommended usage
 * <p>
 * See following example for recommended usage:
 * <p>
 * ``` java
 * String theKey = null;
 * try {
 * theKey = locker.leaseProcess("myProcess", LocalDateTime.now().plusMinutes(30));
 * // do your stuff
 * while (pageOfRecords.hasNextPage()) {
 * // process page
 * locker.renewLease("myProcess", theKey, LocalDateTime.now().plusMinutes(30));
 * }
 * } catch (ProcessIsLockedException ex) {
 * // process is running somewhere else - just log it
 * logger.info("Process myProcess is running elsewhere, skipping this execution and will try next time.");
 * } finally {
 * Optional.ofNullable(theKey)
 * .ifPresent(it -> locker.releaseProcess("myProcess", it));
 * }
 * ```
 * <p>
 * ## Automatic lock extension
 * <p>
 * If you cannot estimate the proper lease time you can take advantage of automatic asynchronous lock prolonging process.
 * There are two special forms of lease methods that accept `LockRestorer` implementation:
 * <p>
 * - `String leaseProcess(String processName, Date until, LockRestorer lockerRestorer)`
 * - `String leaseProcess(String processName, Date until, int waitForLockInMilliseconds, LockRestorer lockRestorer)`
 * <p>
 * The last parameter represents your logic implementing the LockRestorer interface that returns flag signalizing whether
 * your process already finished or not.
 * <p>
 * By calling these lease methods a new instance of CheckLockTimerTask is created and scheduled and periodically calls your
 * LockRestorer implementation to determine whether lock needs to be prolonged.
 * <p>
 * Lock is renewed until one of the following happens:
 * <p>
 * - the maximum number of checks has been reached (the constant MAX_RENEW_COUNT = 29, i.e. checks during about
 *   9.7 lease periods, so the lock is kept for about 10.7 lease periods)
 * - the lock has already been unlocked using the releaseProcess method
 * - the process signalizes TRUE in method lockRestorer.isFinished()
 * <p>
 * CheckLockerTimerTask is triggered every third of the lock validity and each renewal sets the expiry one whole validity
 * after the check, so that one failed extension is retried before the lease expires (eg if the lock validity is set to
 * 30min, the lock is checked every 10 minutes and expires 30 minutes after the last successful renewal).
 * `LockRestorer.isFinished()` is therefore called three times per lock validity. An expired lease cannot be renewed:
 * use a validity of at least several seconds, because database time
 * may have only second precision (e.g. MySQL `DATETIME`, Oracle `SYSDATE`). There is no hard guarantee
 * the CheckLockerTimerTask will be invoked by the system.
 * It uses standard `java.util.concurrent.ScheduledExecutorService.scheduleAtFixedRate` which may not invoke tasks when
 * system is under pressure.
 *
 * @author Jan Novotný, FG Forrest a.s. (c) 2007
 */
@CommonsLog
public class Locker implements InitializingBean, ApplicationContextAware {
    private static final int UUID_LENGTH = 36;
    private static final int MAX_UNLOCK_KEY_LENGTH = 255;
    @Getter
    private final Map<String, LockRestorer> processMap = new ConcurrentHashMap<>();
    /**
     * If set to true Locker with silently disable itself in case datasource is not present in application context.
     */
    @Setter
    private boolean skipIfDataSourceNotPresent = true;
    /**
     * Name of the {@link DataSource} bean that will be looked up in {@link #applicationContext} in case no data source
     * is supplied from outside.
     */
    @Setter
    private String dataSourceName = "dataSource";
    /**
     * Name of the {@link PlatformTransactionManager} bean that will be looked up in {@link #applicationContext} in case
     * no transaction manager is supplied from outside.
     */
    @Setter
    private String transactionManagerName = "transactionManager";
    /**
     * Name of the preferred {@link ScheduledExecutorService} if there are multiple ones in the context
     */
    @Setter
    private String preferredScheduledExecutorService;
    /**
     * Name of the preferred {@link InstanceIdProvider} if there are multiple ones in the context
     */
    @Setter
    private String preferredInstanceIdProvider;
    /**
     * Default count of retry attempts when lease / renew lease fails. A lost lease is never retried - it is terminal.
     */
    @Setter
    private int retryTimes = 20;
    /**
     * Default time to wait between repeated attempts to renew lease after a storage failure.
     */
    @Setter
    private long defaultRetryWaitTime = 3000L;
    @Setter
    private ApplicationContext applicationContext;
    @Setter
    private LockStorage lockStorage;
    @Setter
    private ResourceAccessor resourceAccessor;
    private ScheduledExecutorService scheduledExecutorService;
    private InstanceIdProvider instanceIdProvider;

    /**
     * Internal flag, if set to TRUE, locker will throw exceptions on every call.
     * Locker in this state is inoperable.
     */
    private boolean switchOff;

    /**
     * Creates lock persister on specific dataSource and transactionManager.
     *
     * @param ds                 data source
     * @param transactionManager transaction manager
     * @param resourceAccessor   implementation for accessing SQL queries
     * @param resourceLoader     implementation for loading Spring {@link org.springframework.core.io.Resource}
     * @return default {@link LockStorage} implementation
     */
    public static LockStorage createDefaultLockStorage(
            DataSource ds, PlatformTransactionManager transactionManager,
            ResourceAccessor resourceAccessor, ResourceLoader resourceLoader) {
        final DefaultDatabaseLockStorage lockPersister = new DefaultDatabaseLockStorage();
        lockPersister.setResourceAccessor(resourceAccessor);
        lockPersister.setDataSource(ds);
        lockPersister.setTransactionManager(transactionManager);
        lockPersister.setResourceLoader(resourceLoader);

        final TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        lockPersister.setTransactionTemplate(transactionTemplate);

        return lockPersister;
    }

    @Override
    public void afterPropertiesSet() {
        if (resourceAccessor == null) {
            this.resourceAccessor = new DefaultResourceAccessor(applicationContext, "UTF-8", "classpath:/META-INF/darwin/sql/");
        }

        //defaults
        final ConfigurableListableBeanFactory beanFactory = ((AbstractApplicationContext) applicationContext).getBeanFactory();
        final boolean dataSourcePresent = beanFactory.containsBean(dataSourceName);
        final boolean transactionManagerPresent = beanFactory.containsBean(transactionManagerName);
        if (dataSourcePresent) {
            final DataSource ds = (DataSource) applicationContext.getBean(dataSourceName);
            final PlatformTransactionManager transactionManager = transactionManagerPresent ?
                    (PlatformTransactionManager) applicationContext.getBean(transactionManagerName) : null;
            if (lockStorage == null) {
                lockStorage = createDefaultLockStorage(ds, transactionManager, resourceAccessor, applicationContext);
            }
        } else {
            if (skipIfDataSourceNotPresent) {
                switchOff = true;
            } else {
                throw new IllegalStateException("DataSource not accessible and skipIfDataSourceNotPresent " +
                        "flag is not set. Cannot perform database locking.");
            }
        }
    }

    /**
     * Returns true if process can be leased. Result is not guaranteed though - method may return TRUE at one time
     * and event then leasing attempt in the next second may fail.
     *
     * @param processName
     * @return
     */
    public boolean canLease(String processName) {
        return lockStorage.getProcessLock(processName, normalizeDate(LocalDateTime.now())) != LockState.LEASED;
    }

    /**
     * Method stores lock on particular process.
     *
     * @param processName name of the process we want to lock
     * @param until       date until lock should be kept providing no one has unlock it by then
     * @return key for unlocking stored lock
     */
    public String leaseProcess(final String processName, final LocalDateTime until, int waitForLockInMilliseconds)
            throws ProcessIsLockedException {
        // configuration error is deterministic, do not wait for it in the retry loop
        assertInstanceIdFitsUnlockKey();
        return doWithRetry(() -> {
            try {
                return leaseProcess(processName, until);
            } catch (ProcessIsLockedException e) {
                // mask exception to RuntimeException
                throw new RuntimeException(e);
            }
        }, waitForLockInMilliseconds, retryTimes);
    }

    /**
     * Method stores lock on particular process.
     *
     * @param processName name of the process we want to lock
     * @param until       date until lock should be kept providing no one has unlock it by then
     * @return key for unlocking stored lock
     */
    public String leaseProcess(String processName, LocalDateTime until) throws ProcessIsLockedException {
        checkStatus();
        assertInstanceIdFitsUnlockKey();
        //verify there is no lock
        checkExistingLock(processName);

        try {
            until = normalizeDate(until);
            // the random part must not contain the instance delimiter: instance cleanup takes everything from the
            // first delimiter on as the instance identifier
            final String unlockKey = enhanceUnlockKey(UUID.randomUUID().toString());
            final LockState lockState = createLock(processName, until, unlockKey);
            Assert.isTrue(lockState == LockState.LEASED, "Lock was not created!");

            final String cleanedUnlockKey = cleanUnlockKey(unlockKey);
            if (log.isDebugEnabled()) {
                log.debug("Process " + processName + " locked with unlockKey " + cleanedUnlockKey +
                        " until " + until);
            }

            return cleanedUnlockKey;
        } catch (DataIntegrityViolationException ex) {
            //create lock could happen simultaneously - in that case throw ProcessIsLockedException
            final String msg = "Process " + processName + " has a foreign valid lock. Cannot register new one!";
            log.warn(msg);
            throw new ProcessIsLockedException(msg);
        }

    }

    /**
     * Stores the lock. MySQL may roll back one of two simultaneous inserts of the same process (two nodes taking over
     * an expired lock) as a deadlock instead of reporting a duplicate key: the insert is then repeated once, so that
     * the unique constraint decides - a duplicate key means another node holds the lock.
     */
    private LockState createLock(String processName, LocalDateTime until, String unlockKey) {
        try {
            return lockStorage.createLock(processName, until, unlockKey);
        } catch (DeadlockLoserDataAccessException ex) {
            log.info("Insert of the lock of process " + processName + " lost a deadlock, repeating it once: " + ex.getMessage());
            return lockStorage.createLock(processName, until, unlockKey);
        }
    }

    /**
     * Method stores lock on particular process and start lock restorer. A missing `ScheduledExecutorService` is
     * reported before the lock is acquired; when the restorer cannot be scheduled, the lock is released again and
     * the exception is rethrown.
     *
     * @param processName    name of the process we want to lock
     * @param until          date until lock should be kept providing no one has unlock it by then
     * @param lockerRestorer asked by every scheduled check whether the process has finished - the lease is renewed
     *                       only while it has not; `null` leases without renewal
     * @return key for unlocking stored lock
     * @throws ProcessIsLockedException when lock is already leased
     */
    public String leaseProcess(String processName, LocalDateTime until, LockRestorer lockerRestorer) throws ProcessIsLockedException {
        checkScheduledExecutorService(lockerRestorer);
        final String unlockKey = leaseProcess(processName, until);
        startLockRestorer(processName, until, lockerRestorer, unlockKey);
        return cleanUnlockKey(unlockKey);
    }

    /**
     * Method stores lock on particular process and start lock restorer. A missing `ScheduledExecutorService` is
     * reported before the lock is acquired; when the restorer cannot be scheduled, the lock is released again and
     * the exception is rethrown.
     *
     * @param processName               name of the process we want to lock
     * @param until                     date until lock should be kept providing no one has unlock it by then
     * @param waitForLockInMilliseconds wait between the `retryTimes` attempts to acquire the lock
     * @param lockerRestorer            asked by every scheduled check whether the process has finished - the lease is
     *                                  renewed only while it has not; `null` leases without renewal
     * @return key for unlocking stored lock
     * @throws ProcessIsLockedException when lock is already leased
     */
    public String leaseProcess(String processName, LocalDateTime until, int waitForLockInMilliseconds, LockRestorer lockerRestorer) throws ProcessIsLockedException {
        checkScheduledExecutorService(lockerRestorer);
        final String unlockKey = leaseProcess(processName, until, waitForLockInMilliseconds);
        startLockRestorer(processName, until, lockerRestorer, unlockKey);
        return cleanUnlockKey(unlockKey);
    }

    /**
     * Renews lease date for particular process, if you have correct unlock key. Only an unexpired lease owned by
     * the unlock key can be renewed - lost ownership is terminal and reported immediately, while a failure of the lock
     * storage (e.g. a transient database error) is retried `retryTimes` times after `defaultRetryWaitTime`.
     *
     * @param processName name of the process we want to have the lock renewed
     * @param unlockKey   key obtained during lock leasing
     * @param until       date until lock should be kept providing no one has unlock it by then
     * @throws ProcessIsLockedException when the lease expired, does not exist or is owned by another unlock key
     */
    public void renewLease(final String processName, final String unlockKey, final LocalDateTime until) throws ProcessIsLockedException {
        checkStatus();
        for (int attempt = 1; ; attempt++) {
            try {
                renewLeaseOnce(processName, unlockKey, until);
                return;
            } catch (RuntimeException ex) {
                if (attempt >= retryTimes) {
                    throw ex;
                }
                log.warn("Failed to renew lease of process " + processName + ": " + ex.getMessage() +
                    ". Waiting " + defaultRetryWaitTime + " milliseconds to retry the attempt.");
                try {
                    Thread.sleep(defaultRetryWaitTime);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
    }

    /**
     * Renews an unexpired lease with a single attempt and no internal retry delays, for callers such as the scheduled
     * lock restorer that have their own next check. JDBC calls still depend on data source and driver timeouts.
     *
     * @param processName name of the process we want to have the lock renewed
     * @param unlockKey   key obtained during lock leasing
     * @param until       date until lock should be kept providing no one has unlock it by then
     * @throws ProcessIsLockedException when the lease expired, does not exist or is owned by another unlock key
     */
    public void renewLeaseOnce(final String processName, final String unlockKey, final LocalDateTime until) throws ProcessIsLockedException {
        final String enhancedUnlockKey = enhanceUnlockKey(unlockKey);
        checkStatus();
        // A missing, expired or replaced owner cannot become valid by retrying its old key.
        final LocalDateTime normalizedUntil = normalizeDate(until);
        final LockState result = lockStorage.renewLease(processName, enhancedUnlockKey, normalizedUntil);
        if (result == LockState.AVAILABLE) {
            throw new ProcessIsLockedException("Cannot renew process " + processName + ": lease expired or ownership was lost.");
        }
    }

    /**
     * Releases all processes associated with the current instance.
     *
     * @return The number of processes that were released.
     */
    public int releaseProcessesForInstance() {
        final String instanceId = getInstanceId();
        final List<String> processesToRemove = processMap
                .keySet()
                .stream()
                .filter(i -> i.endsWith(instanceId))
                .collect(Collectors.toList());

        processesToRemove.forEach(processMap::remove);
        final int removedLocks = lockStorage.releaseProcessesForInstance(instanceId);
        if (removedLocks > 0) {
            log.info("Removed " + removedLocks + " old locks for instance `" + instanceId + "`");
        }
        return removedLocks;
    }

    /**
     * Release lock you are owner of. Ownership is based on unlock key.
     *
     * @param processName name of the process we want to have the lock renewed
     * @param unlockKey   key obtained during lock leasing
     */
    public void releaseProcess(final String processName, final String unlockKey) {
        final String enhancedUnlockKey = enhanceUnlockKey(unlockKey);

        checkStatus();
        if (processName == null) {
            String msg = "Cannot release process without a processName " +
                "(method was called with null processName).";
            log.error(msg);
            throw new IllegalArgumentException(msg);
        }
        if (enhancedUnlockKey == null) {
            String msg = "Cannot release process without an unlockKey (method was called with null unlockKey).";
            log.error(msg);
            throw new IllegalArgumentException(msg);
        }
        processMap.remove(processName + enhancedUnlockKey);
        final LockState lockState = lockStorage.releaseProcess(processName, enhancedUnlockKey);
        Assert.isTrue(lockState == LockState.AVAILABLE, "Lock was not released!");
    }

    /**
     * Inits timerTask for checking locker.
     */
    private void setupCheckLockTimerTask(String processName, LocalDateTime until, LockRestorer lockerRestorer,
                                         LocalDateTime now, String unlockKey) {
        if (lockerRestorer != null) {
            final long renewTime = Duration.between(now, until).toMillis();
            // Each renewal extends the lease by renewTime and an expired lease cannot be renewed, so checks run
            // several times per lease: one transiently failed renewal is retried by the next check while the
            // previous lease is still valid. Non-positive lease fails in scheduleAtFixedRate (the lock is released).
            final long period = renewTime > 0 ?
                Math.max(1L, renewTime / CheckLockTimerTask.CHECKS_PER_LEASE) : renewTime;
            final long delayTime = Math.max(0L, period);
            processMap.put(processName + unlockKey, lockerRestorer);
            final CheckLockTimerTask timerTask = new CheckLockTimerTask(this, processName, unlockKey, renewTime);
            timerTask.setScheduledFuture(
                getScheduledExecutorService().scheduleAtFixedRate(timerTask, delayTime, period, TimeUnit.MILLISECONDS)
            );
        }
    }

    /**
     * Starts the lock restorer of a just acquired lock. When it cannot be started, the lock is released: the caller
     * gets no unlock key, so the process would stay locked until the lease expires.
     */
    private void startLockRestorer(String processName, LocalDateTime until, LockRestorer lockerRestorer, String unlockKey) {
        final String enhancedUnlockKey = enhanceUnlockKey(unlockKey);
        try {
            setupCheckLockTimerTask(processName, until, lockerRestorer, LocalDateTime.now(), enhancedUnlockKey);
        } catch (RuntimeException ex) {
            processMap.remove(processName + enhancedUnlockKey);
            try {
                lockStorage.releaseProcess(processName, enhancedUnlockKey);
            } catch (RuntimeException releaseFailure) {
                ex.addSuppressed(releaseFailure);
            }
            throw ex;
        }
    }

    /**
     * A missing scheduler is a configuration error - it is reported before acquiring a lock that could not be renewed.
     */
    private void checkScheduledExecutorService(LockRestorer lockerRestorer) {
        if (lockerRestorer != null) {
            // a switched-off locker needs no scheduler, report the real cause
            checkStatus();
            getScheduledExecutorService();
        }
    }

    /**
     * Returns the scheduler of lock restorers: the configured one, the only one in the context or the preferred one.
     */
    private ScheduledExecutorService getScheduledExecutorService() {
        if (scheduledExecutorService == null) {
            final Map<String, ScheduledExecutorService> scheduledExecutors = applicationContext.getBeansOfType(ScheduledExecutorService.class);
            if (!scheduledExecutors.isEmpty()) {
                if (scheduledExecutors.size() == 1) {
                    scheduledExecutorService = scheduledExecutors.values().iterator().next();
                } else {
                    scheduledExecutorService = scheduledExecutors.get(preferredScheduledExecutorService);
                }
            }
            Assert.notNull(scheduledExecutorService, "Scheduled executor service not found!");
        }
        return scheduledExecutorService;
    }

    /**
     * Unlock key is a UUID followed by the instance identifier and must fit the 255 characters of the lock table.
     */
    private void assertInstanceIdFitsUnlockKey() {
        Assert.isTrue(
            UUID_LENGTH + getInstanceId().length() <= MAX_UNLOCK_KEY_LENGTH,
            "Instance identifier is too long for an execution lock."
        );
    }

    private String cleanUnlockKey(String unlockKey) {
        if (unlockKey == null)
            return null;

        return unlockKey.replace(getInstanceId(), "");
    }

    private String enhanceUnlockKey(String unlockKey) {
        if (unlockKey == null || unlockKey.endsWith(getInstanceId()))
            return unlockKey;

        return unlockKey + getInstanceId();
    }

    private String getInstanceId() {
        return InstanceIdProvider.INSTANCE_DELIMITER + getInstanceIdProvider().getInstanceId();
    }

    private InstanceIdProvider getInstanceIdProvider() {

        if (instanceIdProvider == null) {
            final Map<String, InstanceIdProvider> instanceIdProviders = applicationContext.getBeansOfType(InstanceIdProvider.class);
            if (!instanceIdProviders.isEmpty()) {
                if (instanceIdProviders.size() == 1) {
                    instanceIdProvider = instanceIdProviders.values().iterator().next();
                } else {
                    instanceIdProvider = instanceIdProviders.get(preferredInstanceIdProvider);
                }
            }
            if (instanceIdProvider == null)
                instanceIdProvider = () -> InstanceIdProvider.DEFAULT_INSTANCE_ID;
        }
        return instanceIdProvider;
    }

    /**
     * Check whether there is existing non-expired lock for particular processName.
     *
     * @param processName name of the process we want to have the lock renewed
     * @throws ProcessIsLockedException if there is valid lock for this process
     */
    private void checkExistingLock(String processName) throws ProcessIsLockedException {
        checkStatus();
        final LockState lockState = lockStorage.getProcessLock(processName, normalizeDate(LocalDateTime.now()));
        if (lockState == LockState.LEASED) {
            final String msg = "Process " + processName + " has a foreign valid lock. Cannot register new one!";
            log.info(msg);
            throw new ProcessIsLockedException(msg);
        } else if (lockState == LockState.LEASED_EXPIRED) {
            if (log.isDebugEnabled()) {
                log.debug("Releasing expired lock for process " + processName);
            }
            final LockState theLockState = lockStorage.releaseProcess(processName, null);
            Assert.isTrue(theLockState == LockState.AVAILABLE, "Lock was not released!");
        }
    }

    /**
     * Normalizes application server date against shared database time. There may be cases when date and time
     * of the application server differs from the date and time of the database server and then until argument might
     * behave unexpectedly.
     */
    private LocalDateTime normalizeDate(LocalDateTime until) {
        final Duration diff = Duration.between(LocalDateTime.now(), until);
        final LocalDateTime databaseTime = lockStorage.getCurrentDatabaseTime();
        return databaseTime.plus(diff);
    }

    /**
     * Checks whether locker is not switched off.
     */
    private void checkStatus() {
        if (switchOff) {
            String msg = "Locker is switched off - no data source accessible.";
            log.error(msg);
            throw new IllegalStateException(msg);
        }
    }

    /**
     * Executes passed logic. If process is already leased it waits for specified amount of milliseconds and tries logic
     * again. If it fails again it repeats at most X times (as specified in `times` argument). If passed logic finishes
     * with other than {@link ProcessIsLockedException} exception, exception is immediately thrown.
     */
    private <T> T doWithRetry(Supplier<T> supplier, long waitForLockInMilliseconds, int times) throws ProcessIsLockedException {
        for (int i = 1; i <= times; i++) {
            try {

                return supplier.get();

            } catch (RuntimeException ex) {
                if (ex.getCause() instanceof ProcessIsLockedException) {
                    log.info("Lock is already leased, waiting " + waitForLockInMilliseconds +
                            " milliseconds to get it.");
                } else {
                    log.warn("Exception was returned: " + ex.getMessage() + ". Waiting " +
                            waitForLockInMilliseconds + " milliseconds to retry the attempt.");
                }
                //when process cannot be leased, wait for lock specified time
                try {
                    Thread.sleep(waitForLockInMilliseconds);
                } catch (InterruptedException e) {
                    //continue
                }

                if (i >= times) {
                    //too many attempts
                    if (ex.getCause() instanceof ProcessIsLockedException) {
                        throw (ProcessIsLockedException) ex.getCause();
                    } else {
                        throw ex;
                    }
                }
            }
        }

        throw new IllegalStateException(
                "Not expected to reach there - either exception should be already thrown or result should be returned!"
        );
    }

}
