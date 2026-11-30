# How to integrate Darwin to your project

Include Darwin library in your Maven descriptor (`pom.xml`):

``` xml
<dependency>   
    <groupId>one.edee.oss</groupId>   
    <artifactId>darwin</artifactId>   
    <version>1.0.1</version>
</dependency>
```

Or Gradle:

```
dependencies {
    compile 'one.edee.oss:darwin:1.0.1'
}
```

Darwin needs Spring Framework 5.3+ (`spring-context`, `spring-jdbc` and `spring-tx`) but does not bring it - its Spring
dependencies are `provided`, so the application uses its own Spring version.

## Use in your Spring Java Configuration

Declare Darwin bean in your Spring Java Config:

``` java
@Configuration
@Import(DarwinConfiguration.class)
public class YourNameOfConfigFile {

    @Bean
    public Darwin nameOfYourSchemaComponent(ApplicationContext applicationContext) {
        return new DarwinBuilder(applicationContext, "name_of_your_component", "1.0")              
                .withResourcePath("classpath:/META-INF/name_of_your_component/sql/")
                .build();
    }

}
```

The path to the resource folder expects another subfolder (or more subfolders for different platforms) specifying 
the platform the scripts are aimed for. In above example MySQL migration scripts would be placed in the folder: 
`/META-INF/name_of_your_component/sql/mysql/`.

## Applications with many Spring contexts

An application may start a number of child contexts under one root context, each with its own Darwin. When the root
context keeps its configuration open until all its children have started (it is active and
`getBeanFactory().isConfigurationFrozen()` returns false) and freezes it at the end of the start, Darwin reads the
stored versions and finished patches of all components once and the instances that follow recognize their up-to-date
components without asking the database. Anything the state read at start does not confirm is checked in the database
as usual. The state is released on the first event of the root context after its configuration has been frozen, when
the root context closes, or five minutes after its last use. A plain Spring application freezes the configuration
before it creates its regular singletons, so the state serves at most the beans created earlier in its refresh
(e.g. dependencies of post-processors) and is released when the refresh completes.

Tests that delete records of the Darwin tables while such a root context starts must call
`one.edee.darwin.utils.StartupCache.clear()` afterwards - otherwise Darwin would consider the deleted components
up to date.
