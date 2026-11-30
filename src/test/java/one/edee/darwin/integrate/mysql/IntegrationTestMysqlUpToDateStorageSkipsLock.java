package one.edee.darwin.integrate.mysql;

import one.edee.darwin.integrate.IntegrationTestUpToDateStorageSkipsLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpToDateStorageSkipsLock} on Mysql.
 */
@ActiveProfiles("MYSQL")
public class IntegrationTestMysqlUpToDateStorageSkipsLock extends IntegrationTestUpToDateStorageSkipsLock {

}
