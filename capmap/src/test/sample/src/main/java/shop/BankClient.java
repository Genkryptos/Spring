package shop;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
@FeignClient(name = "bank") interface BankClient { @PostMapping("/debit") void debit(long amount); }
