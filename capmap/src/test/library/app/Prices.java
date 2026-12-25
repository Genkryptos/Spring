import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestOperations;
@RestController class Prices {
    private RestOperations rest;
    @GetMapping("/price") String price() { return rest.getForObject("/remote-price", String.class); }
}
