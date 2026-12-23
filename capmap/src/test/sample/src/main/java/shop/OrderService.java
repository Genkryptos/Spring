package shop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
@Service @Slf4j
class OrderService {
    private final OrderRepository repo; private final PaymentGateway gateway; private final Notifier notifier; private final Pricing pricing;
    private final TaxRule taxRule; private final KafkaTemplate<String, Order> kafka; private final ApplicationEventPublisher events;
    @Value("${orders.audit.topic}") private String auditTopic;
    OrderService(OrderRepository repo, @Qualifier("cardGateway") PaymentGateway gateway, Notifier notifier, Pricing pricing, TaxRule taxRule,
                 KafkaTemplate<String, Order> kafka, ApplicationEventPublisher events) {
        this.repo = repo; this.gateway = gateway; this.notifier = notifier; this.pricing = pricing; this.taxRule = taxRule; this.kafka = kafka; this.events = events;
    }
    Order place(Order order) {
        if (order.getCustomer().overLimit(order.getAmount())) {
            throw new IllegalStateException("Order is over the customer limit");
        }
        log.info("placing {}", order.getId());
        Order copy = Order.builder().amount(pricing.price(order)).customer(order.getCustomer()).build();
        taxRule.apply(copy);
        gateway.charge(copy);
        repo.save(copy);
        kafka.send(Routes.TOPIC, copy);
        return copy;
    }
    void cancel(Long id) {
        if (repo.markCancelled(id) == 0) throw new IllegalArgumentException("No such order");
        events.publishEvent(new OrderCancelled(id));
        kafka.send(auditTopic, null);
        notifier.send("cancelled " + id);
    }
}
