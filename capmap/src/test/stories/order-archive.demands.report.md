# Order archive

4 criteria: 2 Exists, 1 Extend, 1 No evidence found.

**0 of 4 verdicts confirmed by a person.** The others are proposals. **1 exists only with limits: is that good enough?**

| | Criterion | Verdict | Status |
|---|---|---|---|
| AC1 | A cancelled order keeps the status CANCELLED. | **Exists** | Proposed |
| AC2 | Cancelled orders are moved to an archive after 90 days. | **Exists**, with limits | Proposed |
| AC3 | Archived orders can be restored. | **Extend** | Proposed |
| AC4 | An order can be paid with a gift card. | **No evidence found** | Proposed |

## AC1: Exists

> A cancelled order keeps the status CANCELLED.

The query behind cancelling sets the status.

**Met:** a cancelled order gets the status CANCELLED

- `shop.OrderRepository#markCancelled(Long)` src/main/java/shop/OrderRepository.java:4

  ~~~~java
  set o.status = 'CANCELLED'
  ~~~~

## AC2: Exists

> Cancelled orders are moved to an archive after 90 days.

A database function moves them, and the setting says 90 days.

**Met:** cancelled orders are moved to an archive

- `src/main/resources/db/functions.sql`:5

  ~~~~sql
  INSERT INTO order_archive SELECT * FROM orders
  ~~~~

**Met:** after 90 days

- `src/main/resources/application.yml`:8

  ~~~~yaml
  after-days: 90
  ~~~~

**Limits**, which the criterion does not mention:

- Only if archive.enabled is true.

## AC3: Extend

> Archived orders can be restored.

Orders are archived, but nothing brings them back.

**Met:** orders are archived

- `src/main/resources/db/functions.sql`:7

  ~~~~sql
  DELETE FROM orders WHERE status = 'CANCELLED'
  ~~~~

**Not found:** they can be restored - Nothing reads order_archive.

Searched in every file of the application:

- restore: in no file

## AC4: No evidence found

> An order can be paid with a gift card.

Nothing in the application mentions gift cards or vouchers.

**Not found:** an order can be paid with a gift card

Searched in every file of the application:

- gift card: in no file
- voucher: in no file

## What this check cannot see

- A search finds only what it is asked for. "No evidence found" is not proof that a feature does not exist.
- Flows leave out MyBatis XML, stored procedures and aspects. A quote from such a file is checked, but not whether it runs.
- 18 library packages are not on the classpath, so some calls cannot be confirmed. Pass --classpath (see README).
- Lombok is used. Generated getters, setters, builders and loggers are recognised by name; other Lombok features are not.
