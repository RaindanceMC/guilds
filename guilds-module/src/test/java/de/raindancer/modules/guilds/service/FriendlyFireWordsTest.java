package de.raindancer.modules.guilds.service;

import static org.assertj.core.api.Assertions.assertThat;

import de.raindancer.core.ui.messages.Messages;
import de.raindancer.core.world.combat.Combat;
import java.io.InputStream;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FriendlyFireWordsTest {

    @Test
    @DisplayName("a hit the guild stops is explained as the guild's friendly fire, not as \"something is protecting that\"")
    void saysWhy(@TempDir Path folder) throws Exception {
        Messages messages = new Messages(folder.resolve("messages.yml"));
        try (InputStream shipped = FriendlyFireService.class.getResourceAsStream("/de/raindancer/modules/guilds/messages.yml")) {
            messages.defineFrom(shipped, () -> "");
        }
        FriendlyFireService fire = new FriendlyFireService(null);
        Combat combat = new Combat();
        fire.open(combat, messages, "RainsGuilds");
        assertThat(messages.keyFor("RainsGuilds", "combat.protected")).isEqualTo(FriendlyFireService.REFUSED);
        assertThat(messages.has(FriendlyFireService.REFUSED)).isTrue();
        assertThat(messages.keyFor("SomebodyElse", "combat.protected")).as("only the guilds' own refusals").isEqualTo("combat.protected");
        fire.close(combat, messages, "RainsGuilds");
        assertThat(messages.keyFor("RainsGuilds", "combat.protected")).isEqualTo("combat.protected");
    }
}
