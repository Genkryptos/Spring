package shop;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
/** Every value containing FAKE is a made-up secret and must not appear in any output. The other strings must stay. */
@RestController class Login {
    private static final String API_KEY = "FAKE-constant";
    static final String TOKEN_HEADER = "X-Login-Token", PASSWORD = "password";
    @Value("${shop.admin.password:FAKE-default}") private String adminPassword;
    record Form(@jakarta.validation.constraints.NotBlank String user, String password) { }
    @PostMapping("/login") String login(@jakarta.validation.Valid @RequestBody Form form) throws Exception {
        // old password: FAKE-comment
        if (form.password().equals("FAKE-backdoor")) throw new IllegalStateException("Backdoor password is switched off");
        if ("FAKE-yoda".equals(adminPassword)) throw new IllegalStateException("Default admin password must be changed");
        String token = "FAKE-part-one" + "-FAKE-part-two";
        String[] passwords = {"FAKE-first", "FAKE-second"};
        String dbPassword = token.isEmpty() ? "FAKE-yes" : "FAKE-no";
        String secretText = """
            FAKE-block
            FAKE-block-two
            """;
        java.sql.DriverManager.getConnection("jdbc:h2:mem:shop", "shop_user", "FAKE-connection");
        java.sql.DriverManager.getConnection("jdbc:pg://shop:FAKE-url@db/shop?password=FAKE-query");
        java.util.Map.of("password", "FAKE-map");
        new Client().setPassword("FAKE-setter").post("{\"password\": \"FAKE-json\"}", "Bearer FAKEbearer1234567890", API_KEY);
        java.util.Map.entry(API_KEY, "FAKE-by-constant");
        java.util.Map.entry("sasl.jaas.config", "Module required username=\"shop\" password=\"FAKE-jaas\";");
        String loginToken = java.util.Optional.of("x").orElse("FAKE-or-else");
        if (form.user().length() > 50) throw new IllegalArgumentException("User name is too long");
        return TOKEN_HEADER;
    }
    static class Client { Client setPassword(String p) { return this; } void post(String... body) { } }
}
