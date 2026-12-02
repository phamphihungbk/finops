# ADR 0006 — Money representation and boundaries

Status: Accepted after explicit Phase 3.1 design approval.

## Representation and scope

Money stores a signed `Long` count of minor units and a `Currency` enum. The range is symmetric, from `-Long.MAX_VALUE` to `Long.MAX_VALUE` inclusive. The excluded `Long.MIN_VALUE` has no positive counterpart in a signed 64-bit integer. Every valid amount can therefore be negated and converted to its absolute value. Zero and negative amounts are valid. Transfer positivity, posting direction, and overdraft restrictions belong to their respective business operations.

| Currency | Decimal places | Minimum | Maximum |
| --- | ---: | ---: | ---: |
| EUR | 2 | -92233720368547758.07 | 92233720368547758.07 |
| JPY | 0 | -9223372036854775807 | 9223372036854775807 |
| KWD | 3 | -9223372036854775.807 | 9223372036854775.807 |

Account uses the same enum and retains its EUR-only policy at the HTTP, domain, and database boundaries. V2 and Account's OpenAPI contract continue to restrict customer accounts to EUR. No schema change is necessary for the new denominations.

## Precision, operations, and errors

A decimal input accepts an optional minus sign, ASCII digits, and an optional decimal point followed by digits. Leading zeros are accepted. A plus sign, whitespace, grouping separators, or exponent notation is invalid. Parse with BigDecimal, set the currency scale using `UNNECESSARY`, and convert the unscaled integer with `longValueExact`. Redundant fractional zeros are accepted. Negative zero collapses to zero. A nonzero fractional minor unit is rejected.

Identity is the pair of currency and minor-unit count. Equality and hashing use both fields. Same-currency `+`, `-`, negation, absolute value, relational comparisons, and sign checks are exact. Addition, subtraction, and negation delegate to checked JVM arithmetic. The constructor also rejects results equal to the excluded minimum. Relational operators use `compareTo` without a global ordering contract. All cross-currency addition, subtraction, and comparison fail.

`MoneyValidationException` distinguishes malformed amount, malformed currency code, unsupported currency, fractional minor units, and currency mismatch. Range violations and overflow raise `ArithmeticException`. Scalar multiplication, division, allocation, and currency conversion are deferred. Business operations that need rounding must choose their own policy.

## Serialization and persistence

A separate Jackson adapter reads a JSON object with exactly two string fields, `amount` and `currency`. It rejects duplicate keys, trailing JSON values, and numeric coercion. Output uses a plain decimal string with the exact scale for the currency. The adapter is module-internal until an HTTP consumer needs a public contract.

Future PostgreSQL tables should store a `BIGINT` for minor units and a separate currency code. Add a check excluding the signed minimum and enforce the supported currency set wherever the persisted operation owns the code. Bind `Long` and the currency code through jOOQ. Rehydrate through `Money.ofMinorUnits` and `Currency.fromCode`. PostgreSQL widens `SUM(bigint)` to `numeric`; retain the wide accumulator and convert its final result exactly before checking the symmetric range. [PostgreSQL numeric types](https://www.postgresql.org/docs/17/datatype-numeric.html) · [PostgreSQL aggregate functions](https://www.postgresql.org/docs/17/functions-aggregate.html)

## Alternatives

BigDecimal storage provides decimal arithmetic and a wider range. Equality and hashing require canonical scale. Its scale and arbitrary-precision integer representation add complexity to each value and operation. PostgreSQL `NUMERIC(p,s)` can round a supplied value to scale before a table constraint inspects it. Minor units have a fixed-size integer representation and a direct database mapping. Decimal conversion remains explicit at the boundary. Performance has not been benchmarked. [JDK BigDecimal](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/math/BigDecimal.html)

JavaMoney supplies established monetary types and policies. A provider and additional interoperability surface add little for three fixed scales and exact operations. `java.util.Currency` supplies registry metadata but would still need an allowlist. A value class wrapping a currency code would also need validation and a scale lookup. A dedicated immutable currency class suits dynamically managed metadata. An enum gives this closed set a single code and scale source.
