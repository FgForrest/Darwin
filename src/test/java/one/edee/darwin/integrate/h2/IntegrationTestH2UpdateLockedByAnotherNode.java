package one.edee.darwin.integrate.h2;

import one.edee.darwin.integrate.IntegrationTestUpdateLockedByAnotherNode;
import org.springframework.test.context.ActiveProfiles;

/**
 * Runs {@link IntegrationTestUpdateLockedByAnotherNode} on H2.
 */
@ActiveProfiles("H2")
public class IntegrationTestH2UpdateLockedByAnotherNode extends IntegrationTestUpdateLockedByAnotherNode {

}
