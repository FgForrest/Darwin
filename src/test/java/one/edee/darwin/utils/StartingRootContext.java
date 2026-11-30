package one.edee.darwin.utils;

import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Root application context that keeps its configuration open after the refresh, as an application does that starts
 * many child contexts and freezes its root only when all of them have started. {@link #finishStart()} freezes the
 * configuration and publishes an event, as such an application does at the end of its start.
 */
public class StartingRootContext extends GenericApplicationContext {

	@Override
	protected void finishBeanFactoryInitialization(ConfigurableListableBeanFactory beanFactory) {
		// unlike the standard refresh the configuration is not frozen here
		beanFactory.setTempClassLoader(null);
		beanFactory.preInstantiateSingletons();
	}

	/**
	 * Finishes the start: freezes the configuration and publishes an event to the context.
	 */
	public void finishStart() {
		getBeanFactory().freezeConfiguration();
		publishEvent("start finished");
	}

}
