package messy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.bind.annotation.*;
/** Shared parent classes: saving a cat must not lead to the code that is only for dogs. */
@RestController class StoresApi {
    private final CatStore cats; private final DogStore dogs; StoresApi(CatStore cats, DogStore dogs) { this.cats = cats; this.dogs = dogs; }
    @PostMapping("/cats") void cat() { cats.save("Tom"); }
    @PostMapping("/dogs") void dog() { dogs.save("Rex"); }
}
abstract class BaseStore { JdbcTemplate jdbc; void save(String n) { check(n); write(n); } protected void check(String n) { } protected abstract void write(String n); }
@Repository class CatStore extends BaseStore { protected void write(String n) { jdbc.update("insert into CAT values (1)"); } }
@Repository class DogStore extends BaseStore {
    @Override protected void check(String n) { super.check(n); if (n.isEmpty()) throw new IllegalArgumentException("A dog needs a name"); }
    protected void write(String n) { jdbc.update("insert into DOG values (1)"); }
}
@Repository class FishStore extends BaseStore { @Override protected void check(String n) { jdbc.update("insert into FISH values (1)"); } protected void write(String n) { } }
