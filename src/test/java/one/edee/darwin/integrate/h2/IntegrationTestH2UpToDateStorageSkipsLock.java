package one.edee.darwin.integrate.h2;

import one.edee.darwin.integrate.IntegrationTestUpToDateStorageSkipsLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpToDateStorageSkipsLock} on H2.
 */
@ActiveProfiles("H2")
public class IntegrationTestH2UpToDateStorageSkipsLock extends IntegrationTestUpToDateStorageSkipsLock {

}
