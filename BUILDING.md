# Building

The `mc26` branch produces two jars from one source tree. Build the Minecraft
1.21.11 release from `main`.

| Profile | paper-api | `api-version` | Output |
|---|---|---|---|
| `mc263` (default) | 26.3 | `26.3` | `target/market-<version>+mc26.3.jar` |
| `mc262` | 26.2 | `26.2` | `target/market-<version>+mc26.2.jar` |

Both compile with `--release 21`. Use the jar that matches the server's Paper API.

## Requirements

- **Java 25** for both builds. Set `JAVA_HOME` to a JDK 25 so the compiler can read the Paper API.
- Maven 3.9+.
- `libs/MultiBank-1.0.0.jar` and `libs/Vault-1.7.3.jar` are in the repository and
  resolved from there (system scope, compile-time only).

## Commands

```sh
# Minecraft 26.2 and the MockBukkit test suite
mvn -B clean package -P mc262

# Minecraft 26.3
mvn -B clean package -P mc263
```

Copy the first jar out of `target/` before running the second command.

The second command deliberately omits `clean`, so both jars end up in `target/`
together.

## Checking a build

```sh
unzip -p target/market-*+mc26.2.jar plugin.yml | grep api-version   # -> 26.2
javap -verbose -cp target/market-*.jar pt.henrique.market.Market | grep major
```

`major` should read `65` (Java 21) for both jars.
