package sample.view;

import io.github.b077as.summer.pages.View;
import lombok.Getter;
import lombok.Setter;
import sample.model.Note;

/** One note, shown in a modal. */
@View("note")
@Getter
@Setter
public class NotePage {
    private Note note;
}
