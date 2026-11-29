package one.edee.darwin.storage;

import one.edee.darwin.model.Platform;
import one.edee.darwin.model.version.VersionDescriptor;
import one.edee.darwin.resources.DefaultResourceMatcher;
import one.edee.darwin.resources.ResourcePatchMediator;
import one.edee.darwin.utils.CountingResourceContext;
import one.edee.darwin.utils.StartingRootContext;
import one.edee.darwin.utils.StartupCache;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A storage that cannot list the finished patches or read the state of all components must answer with an empty
 * result, so that Darwin checks the component the regular way instead of failing the start.
 */
public class DefaultDatabaseDarwinStorageTest {

    @Test
    public void shouldReturnNoFinishedPatchesWhenPlatformHasNoStatement() {
        // Darwin ships no statements for MS SQL - an application using it supplies its own infrastructure statements
        final DefaultDatabaseDarwinStorage storage = storageOn(Platform.MSSQL);

        assertTrue(storage.getFinishedPatchNames("anyComponent", Platform.MSSQL).isEmpty());
    }

    @Test
    public void shouldReturnNoFinishedPatchesWhenPatchTableDoesNotExist() {
        final DefaultDatabaseDarwinStorage storage = storageOn(Platform.H2);

        assertTrue(storage.getFinishedPatchNames("anyComponent", Platform.H2).isEmpty());
    }

    @Test
    public void shouldReadNoStartupSnapshotWhenPlatformLacksStatement() {
        final StartingRootContext root = new StartingRootContext();
        root.refresh();
        try {
            // Darwin ships no statements for MS SQL - the test resources supply only the query of all versions, as an
            // application supplying its own infrastructure statements written for an older Darwin might
            final DefaultDatabaseDarwinStorage storage = new DefaultDatabaseDarwinStorage(
                new DefaultResourceMatcher(), storageCheckerWithTables(Platform.MSSQL)
            );
            storage.setResourceLoader(new CountingResourceContext(root));
            storage.setDataSource(dataSourceReportingUrl("jdbc:sqlserver://localhost"));

            assertNull(storage.getStartupSnapshot(), "Without both statements Darwin must check every component separately");
        } finally {
            StartupCache.clear();
            root.close();
        }
    }

    /**
     * Returns a storage checker that reports existing patch tables on the platform.
     */
    private static StorageChecker storageCheckerWithTables(Platform platform) {
        return new StorageChecker() {
            @Override
            public Platform getPlatform() {
                return platform;
            }

            @Override
            public VersionDescriptor guessVersion(String componentName, DarwinStorage darwinStorage) {
                return null;
            }

            @Override
            public boolean guessPatchAlreadyApplied(String componentName, DarwinStorage darwinStorage, VersionDescriptor checkedVersion) {
                return false;
            }

            @Override
            public boolean existPatchAndSqlTable() {
                return true;
            }
        };
    }

    /**
     * Returns a data source whose connections report the JDBC URL - the platform is recognized from it - and do nothing
     * else.
     */
    private static DataSource dataSourceReportingUrl(String url) {
        final DatabaseMetaData metaData = (DatabaseMetaData) Proxy.newProxyInstance(
            DatabaseMetaData.class.getClassLoader(), new Class<?>[]{DatabaseMetaData.class},
            (proxy, method, args) -> "getURL".equals(method.getName()) ? url : null
        );
        final Connection connection = (Connection) Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
            (proxy, method, args) -> "getMetaData".equals(method.getName()) ? metaData : null
        );
        return new DriverManagerDataSource() {
            @Override
            public Connection getConnection() {
                return connection;
            }
        };
    }

    /**
     * Returns a storage over an empty H2 database that reads the statements of the platform.
     */
    private static DefaultDatabaseDarwinStorage storageOn(Platform platform) {
        final DefaultDatabaseDarwinStorage storage = new DefaultDatabaseDarwinStorage(
            new DefaultResourceMatcher(),
            new DefaultDatabaseStorageChecker(new ResourcePatchMediator(new DefaultResourceMatcher()))
        ) {
            @Override
            public Platform getPlatform() {
                return platform;
            }
        };
        storage.setResourceLoader(new DefaultResourceLoader());
        storage.setDataSource(new DriverManagerDataSource("jdbc:h2:mem:darwinStorageWithoutTables"));
        return storage;
    }

}
