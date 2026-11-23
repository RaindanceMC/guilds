package de.raindancer.modules.guilds.screen;

import de.raindancer.core.platform.util.Scheduling;
import de.raindancer.core.ui.menu.Menu;
import de.raindancer.modules.guilds.GuildsServices;
import de.raindancer.modules.guilds.model.GuildOutcome;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A screen of this module, keeping the menu grammar {@code ScreenGrammarTest} holds against the source: greyed
 * never hidden, every modifier click named in the lore, nothing irreversible without a confirmation, buttons from
 * Core's {@code Icons}, and no refusal that says nothing.
 */
public interface IGuildsScreen {

    Duration TO_ANSWER = Duration.ofSeconds(60);

    void open();

    default String describe() {
        return getClass().getSimpleName();
    }

    /** Says how it went — the outcome's own sentence — and redraws the page on success. */
    static void tell(GuildsServices services, Player viewer, Menu page, GuildOutcome outcome) {
        services.messages().send(viewer, outcome.messageKey());
        if (page != null) {
            page.refresh();
        }
    }

    /**
     * A button whose result the redrawn page shows: success says nothing, anything else still says why.
     */
    static void redraw(GuildsServices services, Player viewer, Menu page, Supplier<GuildOutcome> work) {
        off(services, viewer, work, outcome -> {
            if (outcome == GuildOutcome.SUCCESS) {
                page.refresh();
            } else {
                tell(services, viewer, page, outcome);
            }
        });
    }

    /**
     * Does a guild's work — it reads and writes the database — off the server's threads, then says how it went and
     * redraws the page, on the viewer's own thread.
     */
    static void tell(GuildsServices services, Player viewer, Menu page, Supplier<GuildOutcome> work) {
        off(services, viewer, work, outcome -> tell(services, viewer, page, outcome));
    }

    /** Does a guild's work off the server's threads and says how it went, on the viewer's own thread. */
    static void say(GuildsServices services, Player viewer, Supplier<GuildOutcome> work) {
        off(services, viewer, work, outcome -> services.messages().send(viewer, outcome.messageKey()));
    }

    /** Runs {@code work} off the server's threads and hands what it found to {@code then} on the viewer's own. */
    static <T> void off(GuildsServices services, Player viewer, Supplier<T> work, Consumer<T> then) {
        Scheduling.async(services.plugin(), () -> {
            T done = work.get();
            Scheduling.entity(services.plugin(), viewer, () -> then.accept(done));
        });
    }

    /**
     * Asks for a short text in a window — an anvil whose name field is the answer, checked while typing — and
     * reopens {@code back} afterwards, answered or not. The player never leaves the menus for a name or a tag.
     */
    static void askInWindow(GuildsServices services, Player viewer, Menu back, String title, String start,
                            int longest, Consumer<String> answer) {
        de.raindancer.core.ui.prompt.AnvilInput.open(viewer, title, start == null ? "" : start,
                de.raindancer.core.ui.prompt.Parsers.text(longest),
                typed -> {
                    answer.accept(typed);
                    if (back != null) {
                        back.open();
                    }
                },
                () -> {
                    if (back != null) {
                        back.open();
                    }
                });
    }

}
