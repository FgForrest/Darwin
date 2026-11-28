package one.edee.darwin.integrate.h2;

import one.edee.darwin.integrate.IntegrationTestStoredVersionReadUnderLock;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestStoredVersionReadUnderLock} on H2.
 */
@ActiveProfiles("H2")
public class IntegrationTestH2StoredVersionReadUnderLock extends IntegrationTestStoredVersionReadUnderLock {

}
