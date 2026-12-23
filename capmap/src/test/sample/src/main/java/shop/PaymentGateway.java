package shop;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Primary;
interface PaymentGateway { void charge(Order o); }
@Component("cardGateway") class CardGateway implements PaymentGateway {
    private final BankClient bank; CardGateway(BankClient bank) { this.bank = bank; }
    public void charge(Order o) { bank.debit(o.getAmount()); } }
@Component @Primary class WalletGateway implements PaymentGateway { public void charge(Order o) { throw new UnsupportedOperationException("wallet"); } }
interface Notifier { void send(String text); }
@Component class EmailNotifier implements Notifier { public void send(String text) { } }
@Component class SmsNotifier implements Notifier { public void send(String text) { } }
interface Pricing { long price(Order o); }
@Component class DefaultPricing implements Pricing { public long price(Order o) { return o.getAmount(); } }
@Component @Primary class DiscountPricing implements Pricing { public long price(Order o) { return o.getAmount() / 2; } }
/** No implementation in this repo: must surface as a gap, never disappear. */
interface TaxRule { void apply(Order o); }
