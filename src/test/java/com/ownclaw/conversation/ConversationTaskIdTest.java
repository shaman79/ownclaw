package com.ownclaw.conversation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A chat row comes back on reload with what links it: an answer the task that produced it, and
 * every row the id a live frame names it by.
 */
class ConversationTaskIdTest {

    @Test
    @DisplayName("a saved answer comes back with its task id; anything malformed is not stored")
    void taskIdRoundTrips(@TempDir Path tmp) throws Exception {
        var conversations = new ConversationService(MigratedDatabase.at(tmp.resolve("t.db")));

        conversations.saveMessage("u1", "s1", "assistant", "the menu", List.of(), "a1b2c3d4");
        conversations.saveMessage("u1", "s1", "assistant", "old answer");
        conversations.saveMessage("u1", "s1", "assistant", "odd", List.of(), "ABCDEFGH");

        // All three share a timestamp, so look them up by content rather than by position.
        var byContent = new java.util.HashMap<Object, Object>();
        conversations.getSessionMessages("u1", "s1", null, null).messages()
                .forEach(m -> byContent.put(m.get("content"), m.get("task_id")));
        assertEquals(3, byContent.size());
        assertEquals("a1b2c3d4", byContent.get("the menu"));
        assertNull(byContent.get("old answer"));
        assertNull(byContent.get("odd"), "only a well-formed task id is stored");
    }

    @Test
    @DisplayName("each row comes back with the id it was saved under, and a message with the names of the files sent in it")
    void rowsComeBackWithTheirIds(@TempDir Path tmp) throws Exception {
        var jdbc = MigratedDatabase.at(tmp.resolve("t.db"));
        jdbc.update("INSERT INTO file_attachments (id, user_id, original_name, stored_name) VALUES ('f1', 'u1', 'uplink.log', 'f1.log'), "
                + "('f2', 'u2', 'not hers.csv', 'f2.csv')");
        var conversations = new ConversationService(jdbc);
        String chat = conversations.createSession("u1", "Network");
        String asked = conversations.saveMessage("u1", chat, "user", "use the backup link", List.of("f1", "f2"));
        String answered = conversations.saveMessage("u1", chat, "assistant", "Switched.", List.of(), "a1b2c3d4");
        // Saved in one second, they share a timestamp: matched by content, not by position.
        var ids = new java.util.HashMap<Object, Object>();
        conversations.getSessionMessages("u1", chat, null, null).messages()
                .forEach(m -> {
                    ids.put(m.get("content"), m.get("id"));
                    assertEquals(m.get("role").equals("user") ? "[\"uplink.log\"]" : "null", String.valueOf(m.get("files")));
                });
        assertEquals(java.util.Map.of("use the backup link", asked, "Switched.", answered), ids,
                "what the page names a bubble by, as the read frame names it");
        // Mutation: leave the id out -> a bubble drawn after a reload is never marked read.
    }
}
