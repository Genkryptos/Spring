package shop;
import lombok.Getter;
class Customer { @Getter private String email; private long limit; boolean overLimit(long amount) { return amount > limit; } }
