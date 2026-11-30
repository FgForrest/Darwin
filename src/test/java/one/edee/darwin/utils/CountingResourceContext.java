package one.edee.darwin.utils;

import org.springframework.context.ApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.Resource;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Refreshed application context that counts resource lookups - the root directory of a pattern scan goes through
 * {@link #getResource(String)}.
 */
public class CountingResourceContext extends GenericApplicationContext {
	private final AtomicInteger resourceLookups = new AtomicInteger();

	/**
	 * Creates and refreshes the context.
	 *
	 * @param parent parent context, or null for a standalone context
	 */
	public CountingResourceContext(ApplicationContext parent) {
		super(parent);
		refresh();
	}

	@Override
	public Resource getResource(String location) {
		this.resourceLookups.incrementAndGet();
		return super.getResource(location);
	}

	/**
	 * Returns the number of resource lookups since the context was created.
	 */
	public int getResourceLookups() {
		return this.resourceLookups.get();
	}

}
