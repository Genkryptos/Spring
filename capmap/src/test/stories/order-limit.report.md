# Safer ordering

4 criteria: 1 Exists, 1 Extend, 1 New, 1 Can't tell.

**2 of 4 verdicts confirmed by a person.** The others are proposals. **1 conflicts with what the code does today.**

| | Criterion | Verdict | Status |
|---|---|---|---|
| AC1 | An order above the customer's limit is refused. | **Exists** | Confirmed by Test Reviewer |
| AC2 | When a purchase is called off, the buyer gets a message that names the reason. | **Extend** | Proposed |
| AC3 | An order can be paid with a gift card. | **New**, conflict | Confirmed by Test Reviewer |
| AC4 | Tax is added to the price. | **Can't tell** | Proposed |

## AC1: Exists

> An order above the customer's limit is refused.

Placing an order compares the amount with the customer's limit and refuses the order if it is higher.

**Review by Test Reviewer:** Exists. Read the code.

- `shop.OrderService#place(Order)` src/main/java/shop/OrderService.java:17

  ~~~~java
  if (order.getCustomer().overLimit(order.getAmount())) {
  ~~~~

Flows:

- `HTTP POST /api/orders` (15b39f2853), part of: Place an order. **capmap could not follow every call here, so it may do more than shown**

## AC2: Extend

> When a purchase is called off, the buyer gets a message that names the reason.

Cancelling an order sends a notification.

**Missing:** The message holds only the order id, not the reason.

- `shop.OrderService#cancel(Long)` src/main/java/shop/OrderService.java:32

  ~~~~java
  notifier.send("cancelled " + id);
  ~~~~

Flows:

- `HTTP DELETE /api/orders/{id}` (a86f818251)

## AC3: New

> An order can be paid with a gift card.

No flow mentions gift cards or vouchers.

**Review by Test Reviewer:** New (proposed: No evidence found). Conflicts with what the code does today. Only bank payment is allowed today.

Searched for: gift, card, voucher. Not found anywhere in the flows: gift, voucher.

Closest flows, for the reviewer to rule out:

- `HTTP POST /api/orders` (15b39f2853), part of: Place an order. **capmap could not follow every call here, so it may do more than shown**
- `MESSAGE orders.created` (2bd9798622), part of: Place an order
- `EVENT OrderCancelled` (88d229d6f5)

## AC4: Can't tell

> Tax is added to the price.

Placing an order calls TaxRule, but its implementation is not in this repo.

- `shop.OrderService#place(Order)` src/main/java/shop/OrderService.java:22

  ~~~~java
  taxRule.apply(copy);
  ~~~~

Flows:

- `HTTP POST /api/orders` (15b39f2853), part of: Place an order. **capmap could not follow every call here, so it may do more than shown**

## What this check cannot see

- A search finds only what it is asked for. "No evidence found" is not proof that a feature does not exist.
- Flows leave out MyBatis XML, stored procedures and aspects. A quote from such a file is checked, but not whether it runs.
- 18 library packages are not on the classpath, so some calls cannot be confirmed. Pass --classpath (see README).
- Lombok is used. Generated getters, setters, builders and loggers are recognised by name; other Lombok features are not.
