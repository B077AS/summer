package bench;

import io.github.b077as.summer.data.Id;
import io.github.b077as.summer.data.Table;

@Table("greetings")
public record Greeting(@Id long id, String message) {
}
