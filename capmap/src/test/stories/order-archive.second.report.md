# Order archive

4 criteria: 2 Exists, 1 Extend, 1 No evidence found.

**0 of 4 verdicts confirmed by a person.** The others are proposals.

**Judged twice, the second time by another-model: both runs agree on 1 of 3 that can be compared.** **Check first: AC2, AC3.** The verdicts shown are those of the first run. Agreement is not proof: two runs can make the same mistake.

| | Criterion | Verdict | Status |
|---|---|---|---|
| AC1 | A cancelled order keeps the status CANCELLED. | **Exists** | Proposed, both runs agree |
| AC2 | Cancelled orders are moved to an archive after 90 days. | **Exists** | Proposed, **runs disagree**: Extend |
| AC3 | Archived orders can be restored. | **Extend** | Proposed, **runs disagree**: Extend, not proven |
| AC4 | An order can be paid with a gift card. | **No evidence found** | Proposed, one run only |

## AC1: Exists

> A cancelled order keeps the status CANCELLED.

The query behind cancelling sets the status.

- `shop.OrderRepository#markCancelled(Long)` src/main/java/shop/OrderRepository.java:4

  ~~~~java
  update Order o set o.status = 'CANCELLED' where o.id = ?1
  ~~~~

**Second run:** also Exists.

## AC2: Exists

> Cancelled orders are moved to an archive after 90 days.

A database function moves them, and the setting says 90 days.

- `src/main/resources/db/functions.sql`:5

  ~~~~sql
  INSERT INTO order_archive SELECT * FROM orders
      WHERE status = 'CANCELLED'
  ~~~~
- `src/main/resources/application.yml`:7

  ~~~~yaml
  enabled: true
  ~~~~
- `src/main/resources/application.yml`:8

  ~~~~yaml
  after-days: 90
  ~~~~

**Second run:** Extend. The function moves them, but nothing in the code calls it.

Missing, says the second run: A job that runs the function every day.

- `src/main/resources/db/functions.sql`:5

  ~~~~sql
  INSERT INTO order_archive SELECT * FROM orders
  ~~~~

Searched in every file of the application:

- archive_orders: 1 file, `src/main/resources/db/functions.sql`

## AC3: Extend

> Archived orders can be restored.

Orders are archived, but nothing brings them back.

**Missing:** A way to move an order from order_archive back to orders.

- `src/main/resources/db/functions.sql`:7

  ~~~~sql
  DELETE FROM orders WHERE status = 'CANCELLED'
  ~~~~

Searched in every file of the application:

- restore: in no file
- order archive: 1 file, `src/main/resources/db/functions.sql`

**Second run:** Extend, not proven. There is an archive, but no way back.

Missing, says the second run: Bringing an order back.

Remarks by capmap on the second run:

- evidence[0]: the quote is not in src/main/resources/db/functions.sql: DELETE FROM the_archive
- Extend without a quote that could be checked

## AC4: No evidence found

> An order can be paid with a gift card.

Nothing in the application mentions gift cards or vouchers.

Searched in every file of the application:

- gift card: in no file
- voucher: in no file

**Second run:** it does not judge this criterion.

## What this check cannot see

- A search finds only what it is asked for. "No evidence found" is not proof that a feature does not exist.
- Flows leave out MyBatis XML, stored procedures and aspects. A quote from such a file is checked, but not whether it runs.
- 18 library packages are not on the classpath, so some calls cannot be confirmed. Pass --classpath (see README).
- Lombok is used. Generated getters, setters, builders and loggers are recognised by name; other Lombok features are not.
