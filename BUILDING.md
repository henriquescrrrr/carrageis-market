# Building

Build the Minecraft 1.21.11 jar from `main`. Build the Minecraft 26.2 and 26.3
jars from `mc26`.

| Profile | Paper API | Output |
|---|---|---|
| `mc1211` (default) | 1.21.11 | `target/market-<version>+mc1.21.11.jar` |

## Requirements

- Java 21 or newer and Maven 3.9 or newer.
- The compile-time MultiBank API is included in `libs/MultiBank-1.0.0.jar`.

## Build and test

```sh
mvn -B clean package -P mc1211
```

This runs the MockBukkit tests and produces the shaded plugin jar.
