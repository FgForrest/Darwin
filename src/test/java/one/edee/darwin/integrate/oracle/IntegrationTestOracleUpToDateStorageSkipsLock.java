package one.edee.darwin.integrate.oracle;

import one.edee.darwin.integrate.IntegrationTestUpToDateStorageSkipsLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpToDateStorageSkipsLock} on Oracle.
 */
@ActiveProfiles("ORACLE")
public class IntegrationTestOracleUpToDateStorageSkipsLock extends IntegrationTestUpToDateStorageSkipsLock {

}
