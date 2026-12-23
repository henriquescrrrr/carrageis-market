# Building

The `mc26` branch produces three jars from one source tree. Build the Minecraft
1.21.11 release from `main`.

| Profile | paper-api | `api-version` | Output |
|---|---|---|---|
| `mc264` (default) | 26.4 | `26.4` | `target/market-<version>+mc26.4.jar` |
| `mc263` | 26.3 | `26.3` | `target/market-<version>+mc26.3.jar` |
| `mc262` | 26.2 | `26.2` | `target/market-<version>+mc26.2.jar` |

All three compile with `--release 21`. Use the jar that matches the server's Paper API; the
26.4 jar also runs on 26.4.1.

The jars carry the same `items.yml` and `prices.yml`. Rows for items or potions that a
version does not have are skipped when the shop loads.

## Requirements

- **Java 25** for every build. Set `JAVA_HOME` to a JDK 25 so the compiler can read the Paper API.
- Maven 3.9+.
- `libs/MultiBank-1.0.0.jar` and `libs/Vault-1.7.3.jar` are in the repository and
  resolved from there (system scope, compile-time only).

## Commands

```sh
# Minecraft 26.2 and the MockBukkit test suite
mvn -B clean package -P mc262

# Minecraft 26.3
mvn -B clean package -P mc263

# Minecraft 26.4 and 26.4.1
mvn -B clean package -P mc264
```

`clean` empties `target/`, so copy each jar out before running the next command.
Only `mc262` runs the tests: MockBukkit has no 26.3 or 26.4 build.

## Checking a build

```sh
unzip -p target/market-*+mc26.2.jar plugin.yml | grep api-version   # -> 26.2
javap -verbose -cp target/market-*.jar pt.henrique.market.Market | grep major
```

`major` should read `65` (Java 21) for every jar.
