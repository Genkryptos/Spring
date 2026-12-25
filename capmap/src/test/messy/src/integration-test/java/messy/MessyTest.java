package messy;
import org.springframework.web.bind.annotation.*;
@RestController class MessyTest { @GetMapping("/only-in-tests") void test() { } }
