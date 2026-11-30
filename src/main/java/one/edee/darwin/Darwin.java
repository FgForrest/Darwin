package one.edee.darwin;

import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.extern.apachecommons.CommonsLog;
import one.edee.darwin.exception.ProcessIsLockedException;
import one.edee.darwin.locker.Locker;
import one.edee.darwin.model.Patch;
import one.edee.darwin.model.Platform;
import one.edee.darwin.model.SchemaVersion;
import one.edee.darwin.model.SchemaVersionProvider;
import one.edee.darwin.model.version.VersionComparator;
import one.edee.darwin.model.version.VersionDescriptor;
import one.edee.darwin.resources.*;
import one.edee.darwin.storage.*;
import one.edee.darwin.utils.StartupCache;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.lang.Nullable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Darwin allows you to automatically update your database layer structure. It tracks version of the data model
 * that is currently available in your database and automatically applies patches as the component version grows
 * with newer versions of your software.
 * <p>
 * In short it has following features:
 * <p>
 * - when there are no tables for your component, it uses create.sql script to setup them
 * - when there exists data layer for your component, but newer version of the component starts up, it looks up for
 * patches that fill the gap between current structure of data layer and structure that is expected for new version
 * - when suddenly old patch appears (ie. data layer is in version 2.0 but patch_1.6.sql appears) it looks up whether
 * it was applied and when not it tries to apply it ... this allows parallel development in several branches sharing
 * the same database (assuming patches are not conflicting)
 * - it recovers from errors in patch in a way that it stores information about SQL commands successfully executed so that
 * when applying the same patch again (after it has been corrected by developer) it skips commands already executed and
 * jumps straight to the one that failed last time
 *
 * @author Jan Novotný, FG Forrest a.s. (c) 2007
 */
@CommonsLog
public class Darwin implements InitializingBean, ApplicationContextAware {
	public static final String DARWIN_COMPONENT_NAME = "darwin";
	public static final String DARWIN_COMPONENT_VERSION = "1.1";

	@Getter @Setter private String dataSourceName = "dataSource";
	@Getter @Setter private String transactionManagerName = "transactionManager";
	@Getter @Setter private ResourceAccessor resourceAccessor;
	@Getter @Setter private SchemaVersionProvider modelVersion;
	@Getter @Setter private boolean skipIfDataSourceNotPresent;
	@Getter @Setter private boolean switchOff;
	@Getter @Setter private Locker locker;
	@Getter @Setter private ResourceMatcher resourceMatcher = new DefaultResourceMatcher();
	@Getter @Setter private ResourcePatchMediator resourcePatchMediator;
	@Getter @Setter private DarwinStorage darwinStorage;
	@Getter @Setter private StorageUpdater storageUpdater;
	@Getter @Setter private StorageChecker storageChecker;
	@Getter @Setter private PlatformTransactionManager transactionManager;
	/**
	 * Pause after each failed attempt to lease the update lock while another node holds it. Darwin makes 20 attempts
	 * and the {@link Locker} tries each of them {@code retryTimes} times, so the start gives up after at most 20 times
	 * {@code retryTimes} pauses and fails, unless the other node has updated the database in the meantime.
	 */
	@Getter @Setter private int waitForLockInMilliseconds = 5000;
	@Getter private ApplicationContext applicationContext;

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
        this.applicationContext = applicationContext;
    }

	/**
	 * Executes darwin instance logic.
	 */
	public void evolve() {
    	afterPropertiesSet();
	}

	/**
	 * Initializes Darwin and updates infrastructure tables for it.
	 * Must be called prior calling {@link #updateComponent(String, String)}
	 */
	@Override
	public void afterPropertiesSet() {
		initDefaults();
		if (!isSwitchOff()) {
			//set up itself first
			updateMyself();

			//set up target component
			updateComponent(modelVersion.getComponentName(), modelVersion.getComponentVersion());
		}
	}

	/**
     * This method will initializes default objects needed for autoupdating.
     * Only dbResourceAccessor, resourceMather and resourceNameAnalyzer needs to be set in order to use Darwin.
     * Other objects are created and wired by this method.
     */
    public void initDefaults() {
	    if (this.resourceAccessor == null) {
		    this.resourceAccessor = new DefaultResourceAccessor(applicationContext, "UTF-8", "classpath:/META-INF/darwin/sql/");
	    }
	    if (this.resourceMatcher == null) {
	    	this.resourceMatcher = new DefaultResourceMatcher();
	    }

        //defaults
		final ConfigurableListableBeanFactory beanFactory = ((AbstractApplicationContext) applicationContext).getBeanFactory();
		boolean dataSourcePresent = beanFactory.containsBean(dataSourceName);
        boolean transactionManagerPresent = beanFactory.containsBean(transactionManagerName);
        boolean lockerPresent = beanFactory.containsBean("locker") && beanFactory.getBean("locker") instanceof Locker;
        if (dataSourcePresent) {
            try {
                DataSource ds = applicationContext.getBean(dataSourceName, DataSource.class);
                //noinspection EmptyTryBlock,unused
	            try (final Connection connection = ds.getConnection()) {
	            	// do nothing we just need to check connection is alive
	            }
            } catch (NoSuchBeanDefinitionException | SQLException e) {
                dataSourcePresent = false;
                transactionManagerPresent = false;
            }
        }
        if (dataSourcePresent) {
            DataSource ds = (DataSource) applicationContext.getBean(dataSourceName);
            transactionManager = transactionManagerPresent ?
					(PlatformTransactionManager) applicationContext.getBean(transactionManagerName) : null;

			resourcePatchMediator = new ResourcePatchMediator(resourceMatcher);

			if (storageChecker == null) {
				final DefaultDatabaseStorageChecker defaultChecker = new DefaultDatabaseStorageChecker(resourcePatchMediator);
				defaultChecker.setDataSource(ds);
				defaultChecker.setTransactionManager(transactionManager);
				defaultChecker.setResourceAccessor(resourceAccessor);
				defaultChecker.setResourceMatcher(resourceMatcher);
				defaultChecker.setResourceLoader(applicationContext);
				storageChecker = defaultChecker;
			}
            if (darwinStorage == null) {
				final DefaultDatabaseDarwinStorage defaultPersister = new DefaultDatabaseDarwinStorage(resourceMatcher, storageChecker);
				defaultPersister.setDataSource(ds);
                defaultPersister.setTransactionManager(transactionManager);
				defaultPersister.setResourceLoader(applicationContext);
				darwinStorage = defaultPersister;
			}
            if (storageUpdater == null) {
				final DefaultDatabaseStorageUpdater defaultUpdater = new DefaultDatabaseStorageUpdater(storageChecker);
				defaultUpdater.setResourceAccessor(resourceAccessor);
                defaultUpdater.setDataSource(ds);
                defaultUpdater.setTransactionManager(transactionManager);
				defaultUpdater.setResourceLoader(applicationContext);
				storageUpdater = defaultUpdater;
			}
            if (locker == null) {
				if (lockerPresent) {
					locker = applicationContext.getBean("locker", Locker.class);
				} else {
					locker = new Locker();
					locker.setResourceAccessor(resourceAccessor);
					locker.setApplicationContext(applicationContext);
					locker.setSkipIfDataSourceNotPresent(skipIfDataSourceNotPresent);
					locker.setDataSourceName(dataSourceName);
					locker.setTransactionManagerName(transactionManagerName);
					locker.afterPropertiesSet();
				}
            }
        } else {
            if (!skipIfDataSourceNotPresent) {
                throw new IllegalStateException("DataSource not accessible and skipIfDataSourceNotPresent" +
                        " flag is not set. Cannot perform database check (and possible update).");
            } else {
                switchOff = true;
            }
        }
    }

    /**
     * Performs model evolution of specified component to specified version.
     * Uses default resourceMatcher and resourceNameAnalyzer.
     */
    private void updateComponent(
		@NonNull String componentName,
		@NonNull String componentVersion
	) {
        updateComponent(componentName, componentVersion, this.resourceMatcher);
    }

    /**
     * Darwin serge version, in DB or try guest it. If find nothing then will crate new storage.
     *
     * @param componentName          Name of component which we want update
     * @param componentVersionString version o which we update component, MAX version
     * @param resourceMatcher        {@link ResourceMatcher}
     */
    private void updateComponent(
		@NonNull String componentName,
		@NonNull String componentVersionString,
        @NonNull ResourceMatcher resourceMatcher
	) {
		if(switchOff) {
			if(log.isDebugEnabled()) {
				log.debug("Darwin is switched off - no data source accessible.");
			}
		} else {
			final VersionComparator versionComparator = new VersionComparator();
			final VersionDescriptor currentVersion = new VersionDescriptor(componentVersionString);
			if (isStorageUpToDateAtStart(componentName, currentVersion, resourceMatcher, versionComparator)) {
				if (log.isDebugEnabled()) {
					log.debug("Component " + componentName + " storage contains all patches up to version " + currentVersion + " according to the state read at start - nothing to update.");
				}
				return;
			}

			final VersionDescriptor lastStoredVersion = darwinStorage.getVersionDescriptorForComponent(componentName);
			if (isStorageUpToDate(componentName, lastStoredVersion, currentVersion, resourceMatcher, versionComparator)) {
				if (log.isDebugEnabled()) {
					log.debug("Component " + componentName + " storage contains all patches up to version " + currentVersion + " - nothing to update.");
				}
				return;
			}

			ensureRunsUniquely(
					componentName, lastStoredVersion, versionComparator,
					() -> doUpdateComponent(
							// another node may have updated the component while this one was waiting for the lock
							darwinStorage.getVersionDescriptorForComponent(componentName), componentName, resourceMatcher,
							versionComparator, currentVersion
					),
					() -> isStorageUpToDate(
							componentName, darwinStorage.getVersionDescriptorForComponent(componentName),
							currentVersion, resourceMatcher, versionComparator
					)
			);
		}


    }

	/**
	 * Recognizes a storage that needs no update without taking the cluster lock: the component has a stored version and
	 * every patch (and create script) available for the current version is recorded as finished. Besides the patch
	 * table check it needs a single query, whereas the regular path takes the lock and inserts and checks every patch in
	 * its own transaction. Anything else (a new patch, a component without version or patch records) takes the regular
	 * path under the lock, which checks the same conditions again.
	 */
	private boolean isStorageUpToDate(
		@NonNull String componentName,
		@Nullable VersionDescriptor storedVersion,
		@NonNull VersionDescriptor currentVersion,
		@NonNull ResourceMatcher resourceMatcher,
		@NonNull VersionComparator versionComparator
	) {
		if (storedVersion == null || !storageChecker.existPatchAndSqlTable()) {
			return false;
		}
		final Platform platform = storageChecker.getPlatform();
		return areAllPatchesFinished(
			componentName, platform, darwinStorage.getFinishedPatchNames(componentName, platform),
			currentVersion, resourceMatcher, versionComparator
		);
	}

	/**
	 * Recognizes an up-to-date storage from the state of all components read once while the application starts
	 * ({@link DarwinStorage#getStartupSnapshot()}), without asking the database. The state may only confirm that the
	 * storage is up to date - when it does not (e.g. another node has updated the component after the state was read),
	 * the database is asked as before.
	 */
	private boolean isStorageUpToDateAtStart(
		@NonNull String componentName,
		@NonNull VersionDescriptor currentVersion,
		@NonNull ResourceMatcher resourceMatcher,
		@NonNull VersionComparator versionComparator
	) {
		final StorageSnapshot snapshot = darwinStorage.getStartupSnapshot();
		if (snapshot == null) {
			return false;
		}
		final Platform platform = storageChecker.getPlatform();
		return snapshot.getPlatform() == platform && snapshot.getVersion(componentName) != null &&
			areAllPatchesFinished(
				componentName, platform, snapshot.getFinishedPatchNames(componentName),
				currentVersion, resourceMatcher, versionComparator
			);
	}

	/**
	 * Returns true when every patch (and create script) available for the current version is among the finished ones.
	 */
	private boolean areAllPatchesFinished(
		@NonNull String componentName,
		@NonNull Platform platform,
		@NonNull Set<String> finishedPatches,
		@NonNull VersionDescriptor currentVersion,
		@NonNull ResourceMatcher resourceMatcher,
		@NonNull VersionComparator versionComparator
	) {
		if (finishedPatches.isEmpty()) {
			return false;
		}
		for (Resource resource : resourceAccessor.getSortedResourceList(platform)) {
			final String patchName = resourceMatcher.getPatchNameFromResource(resource);
			if (
				resourceMatcher.isResourceAcceptable(PatchType.EVOLVE, patchName) ||
					resourceMatcher.isResourceAcceptable(PatchType.CREATE, patchName)
			) {
				final Patch patch = new Patch(patchName, componentName, platform, LocalDateTime.now());
				// the create script has no version - it is compared as lower than any version, so it must be finished too
				if (versionComparator.compare(resourceMatcher.getVersionFromPatch(patch), currentVersion) <= 0 &&
					!finishedPatches.contains(patchName)) {
					return false;
				}
			}
		}
		return true;
	}

	/**
	 * This method is used to setup extra Darwin instance that looks up to the Classpath and initializes data
	 * structures for Darwin itself.
	 */
	private void updateMyself() {
		final DefaultResourceAccessor resourceAccessor = new DefaultResourceAccessor(
				applicationContext, "UTF-8", "classpath:/META-INF/lib_db_darwin/sql/"
		);
		final SchemaVersion myVersion = new SchemaVersion(DARWIN_COMPONENT_NAME, DARWIN_COMPONENT_VERSION);
		final Darwin meUpdater = new Darwin();
		meUpdater.setApplicationContext(applicationContext);
		meUpdater.setModelVersion(myVersion);
		meUpdater.setDataSourceName(dataSourceName);
		meUpdater.setTransactionManagerName(transactionManagerName);
		meUpdater.setSkipIfDataSourceNotPresent(skipIfDataSourceNotPresent);
		meUpdater.setResourceAccessor(resourceAccessor);
		meUpdater.initDefaults();
		updateComponent(myVersion.getComponentName(), myVersion.getComponentVersion());
	}

    /**
     * Method which find version of component, or guess it, or create new record about component
     * <p>
     * most needed parameter is on {@link Darwin} himself
     */
	private void doUpdateComponent(
		@Nullable VersionDescriptor lastStoredVersion,
		@NonNull String componentName,
		@NonNull ResourceMatcher resourceMatcher,
		@NonNull VersionComparator versionComparator,
		@NonNull VersionDescriptor currentVersion
	) {
        //if stored version is null create new storage
        final Platform platform = storageChecker.getPlatform();
        //we should try to envelope operation with transaction boundary - some database engines allows to rollback
        final TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        final VersionDescriptor storedVersion = transaction.execute(status -> {
            VersionDescriptor resultVersion = lastStoredVersion;
            if (resultVersion == null) {
                //try to guess version of storage if no record found
                if (storageChecker != null) {
                    resultVersion = storageChecker.guessVersion(componentName, darwinStorage);
						log.info("No version record found for this component." +
								" Guess script detected version: " + resultVersion);
                }
                //if we still have no record about version, we will try to set up new storage
                if (resultVersion == null) {
                    createNewStorage(componentName, platform, resourceMatcher);
                } else {
                    //just update record of stored version
						log.info("There already exists version " + resultVersion + " of the component in database." +
								" Guess script matched it. Storing info to database.");
                    darwinStorage.updateVersionDescriptorForComponent(componentName, resultVersion.toString());
                }
            }
            return resultVersion;
        });

        //update component's storage, if version in DB is smaller then version of component
        updateStorage(
			storedVersion, componentName, currentVersion, platform,
			resourceMatcher, versionComparator
		);

    }

    /**
     * Method which update the component, method use all patches which find on classpath
     * most needed parameter is on {@link Darwin} himself
     */
	private void updateStorage(
		@Nullable VersionDescriptor lastStoredVersion,
		@NonNull String componentName,
		@NonNull VersionDescriptor currentVersion,
		@NonNull Platform platform,
		@NonNull ResourceMatcher resourceMatcher,
		@NonNull VersionComparator versionComparator
	) {
        //get appropriate patches
        final Patch[] patches = resourcePatchMediator.getPatches(
        		resourceAccessor.getSortedResourceList(platform),
                componentName, platform, darwinStorage, storageChecker,
				PatchType.EVOLVE
		);

        if (patches != null) {
            fillMissingPatchesForComponentsCreatedBeforePatchTableWasAvailable(patches, componentName, versionComparator, lastStoredVersion);
            for (final Patch patch : patches) {
                //we should try to envelope operation with transaction boundary - some database engines allows to rollback
                TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                transaction.execute(new TransactionCallbackWithoutResult() {
                    @Override
                    protected void doInTransactionWithoutResult(TransactionStatus status) {
                        if (
                        		resourceMatcher.isResourceAcceptable(PatchType.EVOLVE, patch.getPatchName()) ||
								resourceMatcher.isResourceAcceptable(PatchType.CREATE, patch.getPatchName())
						) {
                            if (versionComparator.compare(resourceMatcher.getVersionFromPatch(patch), currentVersion) <= 0) {
	                            if (!darwinStorage.isPatchFinishedInDb(patch)) {
                                    VersionDescriptor resourceVersion = resourceMatcher.getVersionFromPatch(patch);
									Assert.isTrue(resourceVersion != null, "Resource version must not be null for patch: " + patch.getPatchName());
		                            try {
			                            if (storageChecker.guessPatchAlreadyApplied(componentName, darwinStorage, resourceVersion)) {
				                            log.info("Component " + componentName + " marked as updated to version " + resourceVersion + " because guessing logic matched database contents.");
				                            darwinStorage.markPatchAsFinished(patch);
			                            } else {
				                            storageUpdater.executeScript(patch.getResourcesPath(), componentName,
						                            darwinStorage, storageChecker);
				                            log.info("Component " + componentName + " storage updated to version " + resourceVersion + ".");
			                            }
			                            //update stored version only when resource version is lesser than lastStoredVersion
			                            //and when everything went ok
			                            if (lastStoredVersion == null ||
					                            versionComparator.compare(resourceVersion, lastStoredVersion) > 0) {
                                            darwinStorage.updateVersionDescriptorForComponent(componentName,
                                                resourceVersion.toString());
                                        }
		                            } catch (Exception ex) {
			                            log.error("Failed to update " + componentName + " storage to version " + resourceVersion + ": " + ex.getMessage());
			                            throw ex;
		                            }
                                }
                            }
                        }
                    }
                });
            }
        }
    }

    /**
     * If DARWIN has record about component but there is no record in DARWIN_PATCH for this component
     * we will believe that all patches has been successfully applied and mark them as done in DARWIN_PATCH
     * table.
     *
     * @param patches           list of patches available
     * @param componentName     name of component witch is darwind
     * @param versionComparator version of component which is present in DARWIN
     */
	private void fillMissingPatchesForComponentsCreatedBeforePatchTableWasAvailable(
		@NonNull Patch[] patches,
		@NonNull String componentName,
		@NonNull VersionComparator versionComparator,
		@Nullable VersionDescriptor storedVersion
	) {
        if (storedVersion != null && storageChecker.existPatchAndSqlTable()) {
            if (darwinStorage.isAnyPatchRecordedFor(componentName)) {
                // because there is some record in DARWIN_PATCH table, initial setup check only create script
				// that was skipped in previous versions
				for (final Patch patch : patches) {
					if (resourceMatcher.isResourceAcceptable(PatchType.CREATE, patch.getPatchName())) {
						if (!darwinStorage.isPatchRecordedByResourcePath(patch.getResourcesPath(),patch.getComponentName())) {
							// update only if not created before as failed
							TransactionTemplate transaction = new TransactionTemplate(transactionManager);
							transaction.execute(new TransactionCallbackWithoutResult() {
								@Override
								protected void doInTransactionWithoutResult(TransactionStatus status) {
									darwinStorage.markPatchAsFinished(
											darwinStorage.insertPatchToDatabase(
													patch.getPatchName(), patch.getComponentName(), LocalDateTime.now(), storageChecker.getPlatform()
											)
									);
								}
							});
						}
					}
				}
            } else {
                /*
                  because there is no record about component, but we have record in DARWIN then we add
				  to DARWIN_PATCH all patches which have lesser version than record in DARWIN
                */
				TransactionTemplate transaction = new TransactionTemplate(transactionManager);
				transaction.execute(new TransactionCallbackWithoutResult() {
					@Override
					protected void doInTransactionWithoutResult(TransactionStatus status) {
						for(Patch patch : patches) {
							if(
									resourceMatcher.isResourceAcceptable(PatchType.EVOLVE, patch.getPatchName()) ||
									resourceMatcher.isResourceAcceptable(PatchType.CREATE, patch.getPatchName())
							) {
								if(versionComparator.compare(resourceMatcher.getVersionFromPatch(patch), storedVersion) <= 0) {
									darwinStorage.markPatchAsFinished(
											darwinStorage.insertPatchToDatabase(
													patch.getPatchName(), patch.getComponentName(), LocalDateTime.now(), storageChecker.getPlatform()
											)
									);
								}
							}
						}
					}
				});
            }
        }
    }

    /**
     * Creates new storage of a component.
     */
    private void createNewStorage(
		@NonNull String componentName,
		@NonNull Platform platform,
		@NonNull ResourceMatcher resourceMatcher
	) {
        if (log.isDebugEnabled()) {
            log.debug("No component " + componentName + " storage found. Creating new one.");
        }
        //get appropriate patches
        Patch[] patches = resourcePatchMediator.getPatches(
        		resourceAccessor.getSortedResourceList(platform),
                componentName, platform, darwinStorage, storageChecker,
				PatchType.CREATE
		);
        if (patches != null) {
            for (final Patch patch : patches) {
				//we should try to envelope operation with transaction boundary - some database engines allows to rollback
				TransactionTemplate transaction = new TransactionTemplate(transactionManager);
				transaction.execute(new TransactionCallbackWithoutResult() {
					@Override
					protected void doInTransactionWithoutResult(TransactionStatus status) {
						if(resourceMatcher.isResourceAcceptable(PatchType.CREATE, patch.getPatchName())) {
							try {
								storageUpdater.executeScript(patch.getResourcesPath(), componentName, darwinStorage,
										storageChecker);
								log.info("Component " + componentName + " initial version of storage created.");
							} catch(Exception ex) {
								log.error("Failed to create initial version of " + componentName + " storage: " + ex.getMessage());
								throw ex;
							}
						}
					}
				});
            }

            if (log.isDebugEnabled()) {
                log.debug("Creating new storage for component " + componentName + " finished.");
            }
        }
    }

	/**
	 * Ensures that the provided logic executes uniquely by acquiring a process-level lock
	 * for the specified component. When another node keeps the lock longer than this node waits for it, the start
	 * fails - the application must not run on an outdated database structure - unless the other node has finished
	 * the same update in the meantime.
	 *
	 * @param componentName the name of the component for which the process lock is to be acquired
	 * @param existingVersion the existing version descriptor of the component
	 * @param comparator the comparator used to compare version descriptors
	 * @param logic the logic to execute once the lock is acquired
	 * @param updatedByAnotherNode tells whether the database already contains the result of the logic
	 * @throws IllegalStateException when the lock cannot be acquired and the database is still not up to date
	 */
    private void ensureRunsUniquely(
		@NonNull String componentName,
		@Nullable VersionDescriptor existingVersion,
		@NonNull VersionComparator comparator,
		@NonNull Runnable logic,
		@NonNull BooleanSupplier updatedByAnotherNode
	) {
		final String processName = getLockProcessName(componentName);
		String unlockKey = null;
		try {

			unlockKey = acquireProcessLockKey(componentName, existingVersion, comparator, processName);
			logic.run();

		} catch(ProcessIsLockedException ex) {
			if (updatedByAnotherNode.getAsBoolean()) {
				if (log.isInfoEnabled()) {
					log.info("Process " + processName + " is still locked by another node, which has already updated component " + componentName + ".");
				}
			} else {
				throw new IllegalStateException(
					"Component " + componentName + " cannot be updated: process " + processName +
						" is locked by another node and the database structure is not up to date.", ex
				);
			}
		} finally {
			// the database may have changed - the state of all components read at start must be read again
			StartupCache.invalidateSnapshots();
			//release lock
			if(unlockKey != null) {
				locker.releaseProcess(processName, unlockKey);
			}
		}
	}

    /**
     * Method will try to acquire lock for auto update process. If it fails, it tries several times with
     * {@link #waitForLockInMilliseconds} pause to let another node finish and release the lock.
     *
     * @throws ProcessIsLockedException if process is locked and cannot be acquired
     */
	@Nullable
    private String acquireProcessLockKey(
		@NonNull String componentName,
		@Nullable VersionDescriptor storedVersion,
		@NonNull VersionComparator versionComparator,
		@NonNull String processName
	) throws ProcessIsLockedException {

	    String unlockKey = null;
	    if (lockFunctionalityAvailable(componentName, storedVersion, versionComparator)) {
            int i = 0;
            ProcessIsLockedException lastException = null;
            while (unlockKey == null && i < 20) {
                try {
                    i++;
                    unlockKey = locker.leaseProcess(processName, LocalDateTime.now().plusMinutes(2), waitForLockInMilliseconds);
                } catch (ProcessIsLockedException ex) {
                    lastException = ex;
                    if (log.isInfoEnabled()) {
                        log.info("Process " + processName + " is currently locked ... try " + i + " out of " + 20);
                    }
                }
            }

            if (unlockKey == null && lastException != null) {
                throw lastException;
            }
        }

        return unlockKey;
    }

    /**
     * Check whether lock functionality is available (available since 1.1 of darwin component).
     */
	private boolean lockFunctionalityAvailable(
		@NonNull String componentName,
		@Nullable VersionDescriptor storedVersion,
		@NonNull VersionComparator versionComparator
	) {
        return !(DARWIN_COMPONENT_NAME.equals(componentName) && (storedVersion == null ||
                versionComparator.compare(storedVersion, new VersionDescriptor("1.1")) < 1));
    }

    /**
     * Returns auto update process name.
     */
	@NonNull
    private String getLockProcessName(@NonNull String componentName) {
        return componentName + ":darwinProcess";
    }
}