package sample.repository;

import io.github.b077as.summer.data.Query;
import io.github.b077as.summer.data.Repo;
import sample.model.Note;

import java.util.List;
import java.util.Optional;

/** The {@code notes} table. {@code save}, {@code find}, {@code all}, {@code delete} and {@code count} come with {@link Repo}. */
public interface NotesRepository extends Repo<Note, Long> {
    @Query("select * from notes where text like :like order by id")
    List<Note> matching(String like);

    @Query("select * from notes order by id limit 1")
    Optional<Note> oldest();
}
