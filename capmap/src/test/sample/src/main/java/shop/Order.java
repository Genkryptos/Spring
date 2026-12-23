package shop;
import jakarta.persistence.*;
import jakarta.validation.constraints.*;
import lombok.*;
@Entity @Table(name = "ORDERS") @Data @Builder
class Order { @Id Long id; @Positive long amount; Customer customer; Status status; enum Status { NEW, CANCELLED } }
