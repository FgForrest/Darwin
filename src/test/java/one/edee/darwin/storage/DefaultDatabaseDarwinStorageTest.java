package one.edee.darwin.storage;

import one.edee.darwin.model.Platform;
import one.edee.darwin.resources.DefaultResourceMatcher;
import one.edee.darwin.resources.ResourcePatchMediator;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A storage that cannot list the finished patches must answer with an empty set, so that Darwin takes the regular
 * path under the lock instead of failing the start.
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
