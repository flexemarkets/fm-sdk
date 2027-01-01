# Writing a robot plugin

`com.flexemarkets:fm-spi` is the contract between a robot and the program that
runs it, called the host. A robot written to it ships as a jar of its own. The
host finds the robot, configures it, starts it and stops it without compiling
against it.

You do not need this to write a robot you run yourself. For that, start with
[Your first trading robot](FIRST-ROBOT.md).

```xml
<dependency>
    <groupId>com.flexemarkets</groupId>
    <artifactId>fm-spi</artifactId>
    <version>0.0.24</version><!-- fm-readme-spi-version -->
</dependency>
```

The package has three parts:

| Package | What it holds |
|---|---|
| `fm.service` | the two interfaces a robot implements |
| `fm.manifest` | how a robot describes its parameters |
| `fm.study` | how an experiment describes itself; see [the study contract](STUDY-CONTRACT.md) |

## The two interfaces

```java
public interface Service {
    void start();   // connect, subscribe, schedule; must return promptly
    void stop();    // release everything, including connections and clients
}

public interface ServiceProvider {
    String  name();                     // unique, e.g. "fm-maker"
    Service create(String[] arguments); // -E <endpoint> -C <credential> ...
    default String spiVersion() { return SPI_VERSION; }
}
```

`create` does not start work. The host calls `start()` when it wants the robot
running and `stop()` when it does not.

**Release everything in `stop()`**, network connections above all. A host starts
and stops robots many times during a session, and a client that is not closed
stays in memory until the host runs out of it.

## Register the robot

Name your provider in `META-INF/services/fm.service.ServiceProvider`:

```
com.example.MyRobotProvider
```

A host finds it with `ServiceLoader`:

```java
Map<String, ServiceProvider> catalog = new HashMap<>();
for (ServiceProvider provider : ServiceLoader.load(ServiceProvider.class, loader)) {
    catalog.put(provider.name(), provider);
}
```

## Describe the parameters

A robot ships a manifest in its jar, at `META-INF/fm-manifest.json`: its id, its
name, and its parameters. The manifest's `id` is the provider's `name()`. If the two differ,
the robot can be started but not configured, or the reverse.

Each parameter sits in one of three blocks, which say who may ever set it:

| Block | Who sets it |
|---|---|
| `platform` | the host only: the endpoint and the credential |
| `manager` | the manager of the marketplace, never a participant |
| `user` | the manager, who may fix a value or let participants choose |

`CliBuilder` turns the values into the argument array `create` receives. It
refuses a value from someone who may not set it, a value of the wrong type, and
a number outside the bounds the robot declares. A host uses `CliBuilder` rather
than code of its own, so both sides derive the same arguments.

## Versions

`ServiceProvider.SPI_VERSION` is `"0.0"`. A host accepts a provider whose major
version is the same as its own. An added method or field moves the minor
version. A change that a host or a robot must adapt to moves the major version.

The version of the `fm-spi` package is separate. It changes when the package
does, and `fm-sdk` releases do not move it.

## The Flexemarkets robots

Flexemarkets has a set of robots and command line tools built on this SDK:
market makers and takers, order generators, and programs that run published
experiments. They are not open source. To ask for access, write to
[support@adhocmarkets.com](mailto:support@adhocmarkets.com).
