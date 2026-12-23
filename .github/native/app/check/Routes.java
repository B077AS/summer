package check;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.security.Allow;
import io.github.b077as.summer.security.Auth;
import io.github.b077as.summer.security.Public;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.Post;

import java.util.List;

@Controller
public class Routes {
    @Get("/open") @Public
    public String open() { return "open"; }

    @Get("/me") @Allow
    public String me() { return Auth.id(); }

    @Get("/things") @Public
    public Page<NewThing> things() { return new Page<>(List.of(new NewThing("one")), 1, 10, 1); }

    @Post("/things") @Public
    public NewThing add(NewThing body) { return body; }

    @Post("/echo") @Public
    public NewThing echo(NewThing body) { return body; }
}
