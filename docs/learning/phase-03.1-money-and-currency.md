# Phase 3.1 — Money and currency

## Learning objectives

Trace a decimal amount through exact parsing, checked operations, equality, and serialization. Explain how JVM representation affects precision and overflow. Separate domain invariants from transaction policies and test both examples and general properties.

## Walkthrough

[Currency.kt](../../src/main/kotlin/com/finops/shared/Currency.kt) defines the supported ISO codes and scales. Account uses that enum and independently restricts creation to EUR. [Account.kt](../../src/main/kotlin/com/finops/account/internal/Account.kt) and its V2 check constraint enforce that restriction at different boundaries.

[Money.kt](../../src/main/kotlin/com/finops/shared/Money.kt) validates plain decimal text before constructing a BigDecimal. It uses `setScale(UNNECESSARY)` to reject fractional minor units and `longValueExact` on the unscaled integer. The output path uses the currency scale and `toPlainString`. For example, EUR `10.000` becomes `10.00`, JPY `10.000` becomes `10`, and KWD `10.001` remains `10.001`. EUR `10.001` fails. Compare the numeric bounds in [ADR 0006](../adr/0006-money-representation.md).

BigDecimal combines an unscaled integer with a scale. Precision counts significant digits, while scale locates the decimal point and can be negative. The JVM can keep small unscaled values compact and use BigInteger for larger ones. Constructing from a String interprets that decimal text exactly. Constructing from a Long is exact with scale zero. `BigDecimal.valueOf(long, scale)` interprets a minor-unit count at the given scale. `BigDecimal(double)` exposes the exact decimal expansion of the binary floating-point value. `BigDecimal.valueOf(double)` uses its shortest round-tripping decimal representation and cannot restore precision lost by an earlier calculation. A `MathContext` controls significant-digit precision and rounding. `setScale` controls fractional scale. `stripTrailingZeros` can produce a negative scale and would undermine fixed-scale output if used as the formatting rule. [JDK BigDecimal](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/math/BigDecimal.html)

The final Money class holds a primitive JVM long and a currency reference. Money instances are objects, and a generic collection stores those references. An ordinary value class wraps one property, so it would require grouping the two Money fields into another object or imposing a bit-packed encoding. Value classes can also box at generic or nullable boundaries. The bytecode contains a synthetic constructor bridge for factory access. It delegates to the checked primary constructor. A data class can generate equality and copying. The private constructor and explicit factories keep this domain API small, and explicit equality uses the numeric count and currency. This means canonical aliases share hash keys even though Java BigDecimal equality distinguishes some scales.

Kotlin translates `a + b`, `a - b`, `-a`, and `a < b` to `plus`, `minus`, `unaryMinus`, and a comparison against zero using `compareTo`. These methods also have normal JVM callable names. The checked arithmetic methods trap signed overflow. The constructor handles the separate case where the machine result equals the excluded minimum. Relational operators reject different currencies. Kotlin `==` calls equality and can compare those currencies safely by returning false.

[MoneyValidationException.kt](../../src/main/kotlin/com/finops/shared/MoneyValidationException.kt) gives input and currency failures distinct reasons. Range violations use arithmetic exceptions. Typed results would suit an application boundary that needs to branch on expected validation failures without exceptions. The core factories guarantee that a successfully returned value always satisfies its invariants.

[MoneyJson.kt](../../src/main/kotlin/com/finops/shared/internal/MoneyJson.kt) is a Jackson boundary adapter. It checks JSON types directly instead of relying on string coercion. Decimal strings avoid precision loss from clients that represent JSON numbers with binary floating point. No endpoint or global Jackson setting is added. Future jOOQ code should map minor units to PostgreSQL `BIGINT` and currency to a separate code. A wide SQL aggregate can exceed the allowed Money range even when every input row is valid. Convert its final result exactly.

### Rounding examples

The examples use a target scale of two. Fees, percentage calculations, allocations, and FX each need a business policy. Phase 3.1 applies exact construction with `UNNECESSARY` and keeps these calculations outside the Money API.

| Input | HALF_EVEN | HALF_UP | DOWN | UP | UNNECESSARY |
| --- | ---: | ---: | ---: | ---: | --- |
| 2.345 | 2.34 | 2.35 | 2.34 | 2.35 | Reject |
| 2.355 | 2.36 | 2.36 | 2.35 | 2.36 | Reject |
| -2.345 | -2.34 | -2.35 | -2.34 | -2.35 | Reject |

### Verification strategy

[MoneyTest.kt](../../src/test/kotlin/com/finops/shared/MoneyTest.kt) covers syntax, precision, bounds, overflow, hashing, cross-currency operations, and immutable inputs. [MoneyJsonTest.kt](../../src/test/kotlin/com/finops/shared/internal/MoneyJsonTest.kt) verifies fixed output and rejection of ambiguous input. [MoneyPropertyTest.kt](../../src/test/kotlin/com/finops/shared/MoneyPropertyTest.kt) uses Kotest 5.9.1 generators within JUnit 5. Kotest 6 requires Kotlin 2.2, while this project uses Kotlin 2.1.21. The coroutine bridge runs only on the test classpath. [Kotest 5.9.1](https://github.com/kotest/kotest/releases/tag/v5.9.1) · [Kotest 6 compatibility](https://kotest.io/docs/release6/)

Generators produce combinations beyond a fixed example list. The algebraic property bounds three operands so either grouping remains representable. Separate full-range inputs verify serialization and hashing. Explicit extreme examples exercise boundaries that a random generator may rarely produce. Kotest can shrink failures to simpler examples and reports the random seed for replay. Use `PropTestConfig(seed = ...)` to reproduce a reported seed. [Kotest property functions](https://kotest.io/docs/5.9.x/proptest/property-test-functions.html)

## Hands-on exercises

Work on a scratch branch. Use Java 21 and Docker for the project's Gradle build.

### 1. Floating-point precision

- **Objective:** Compare binary arithmetic and exact decimal construction.
- **Files:** [Money.kt](../../src/main/kotlin/com/finops/shared/Money.kt).
- **Instructions:** Use JShell from the Java 21 JDK or a local test to evaluate `0.1 + 0.2`, String-based BigDecimal addition, and both Double-based construction forms.
- **Expected observations:** Inspect the decimal representations and compare their exact equality.
- **Investigate:** At what point does precision become unrecoverable? Which construction accepts an authoritative decimal?

### 2. BigDecimal equality

- **Objective:** Distinguish numeric equivalence from canonical money identity.
- **Files:** [MoneyTest.kt](../../src/test/kotlin/com/finops/shared/MoneyTest.kt).
- **Instructions:** Compare BigDecimal values built from `10.0` and `10.00` using equality, ordering, hash codes, and a HashSet. Repeat with Money for EUR.
- **Expected observations:** Check whether each set keeps one or two values.
- **Investigate:** When does a data class inherit an equality distinction from its fields?

### 3. Currency precision

- **Objective:** Verify currency-specific handling of fractional digits.
- **Files:** [Currency.kt](../../src/main/kotlin/com/finops/shared/Currency.kt), [MoneyTest.kt](../../src/test/kotlin/com/finops/shared/MoneyTest.kt).
- **Instructions:** Add EUR three-digit, JPY fractional, and KWD three-digit cases. Include a trailing-zero alias. Run `./gradlew test --tests '*MoneyTest'`.
- **Expected observations:** Use outputs and exception reasons to distinguish representable values from fractional minor units.
- **Investigate:** Does the input's stated scale always determine whether the amount is valid?

### 4. Rounding

- **Objective:** Compare rounding behavior for ties and negative inputs.
- **Files:** [Money.kt](../../src/main/kotlin/com/finops/shared/Money.kt).
- **Instructions:** Experiment with `2.345`, `2.355`, and `-2.345` using `HALF_UP`, `HALF_EVEN`, `DOWN`, and `UNNECESSARY`. Compare the results to the table above.
- **Expected observations:** Some modes differ at ties. `UNNECESSARY` rejects inexact changes.
- **Investigate:** Why might fee calculation and allocation need distinct policies?

### 5. Domain invariant bypass

- **Objective:** Locate the boundaries that protect range and currency invariants.
- **Files:** [Money.kt](../../src/main/kotlin/com/finops/shared/Money.kt), [MoneyJsonTest.kt](../../src/test/kotlin/com/finops/shared/internal/MoneyJsonTest.kt).
- **Instructions:** Try constructing Money directly, changing its fields, invoking a copy, adding beyond the domain minimum, and decoding a numeric JSON amount.
- **Expected observations:** Record which attempts fail at compile time and which fail at runtime.
- **Investigate:** Why are both checked JVM arithmetic and a domain range check necessary?

### 6. Property tests and replay

- **Objective:** Observe shrinking and reproduce a financial invariant failure.
- **Files:** [MoneyPropertyTest.kt](../../src/test/kotlin/com/finops/shared/MoneyPropertyTest.kt).
- **Instructions:** Add an ordering or sign property. Introduce a temporary arithmetic defect and run `./gradlew test --tests '*MoneyPropertyTest'`. Capture the shrunk case and seed. Replay with a seeded config, then undo the defect.
- **Expected observations:** Compare the original failing sample with the reported smaller case.
- **Investigate:** What boundary values should the generator or dedicated examples include? Can a poor generator hide the defect?

### 7. Numeric representation

- **Objective:** Compare decimal and minor-unit arithmetic without changing production code.
- **Files:** [Money.kt](../../src/main/kotlin/com/finops/shared/Money.kt), [ADR 0006](../adr/0006-money-representation.md).
- **Instructions:** Create a scratch experiment adding two amounts in both representations and crossing the signed-long boundary. Inspect compiled instructions with `javap -c` and, if useful, inspect allocations with JFR.
- **Expected observations:** Compare conversion steps, overflow handling, and observed allocation sites. Treat measurements as local evidence.
- **Investigate:** When does BigDecimal's wider range outweigh the fixed-scale model? Which costs belong to parsing or object allocation?

## Knowledge check

1. Why can exact decimal inputs become inexact when passed through a Double?
2. How do BigDecimal precision, scale, and unscaled value differ?
3. Why can BigDecimal `equals` and `compareTo` disagree, and how does that affect hash collections?
4. Compare BigDecimal construction from String, Long, and Double with `valueOf`. Which forms preserve user-entered precision?
5. How do EUR, JPY, and KWD turn the same decimal string into different minor-unit values?
6. What protections are needed when using signed integer minor units instead of BigDecimal storage?
7. Why is `Long.MIN_VALUE` excluded, and how can ordinary checked subtraction still produce it?
8. When would `HALF_EVEN`, `HALF_UP`, and `UNNECESSARY` produce different outcomes? Who should choose the mode?
9. How do Kotlin value classes and data classes differ from Money's regular class for representation and invariant protection?
10. Which JVM calls do the Kotlin arithmetic and relational operators translate into?
11. How does Money's equality contract permit hash-based deduplication while rejecting cross-currency ordering?
12. How would a jOOQ mapper round-trip Money through PostgreSQL, including a wide `SUM(bigint)` result?
13. Why use decimal strings in JSON, and what Jackson behavior must the decoder guard against?
14. How do you bound a generator for associativity and replay a failure after shrinking?

## Limitations and learning status

Money handles exact denominated values. Business policies for financial limits, rounding, and posting are still pending. Monetary database mapping is a design contract until a financial table needs it. Learning completion awaits evidence from the exercises or knowledge check.
