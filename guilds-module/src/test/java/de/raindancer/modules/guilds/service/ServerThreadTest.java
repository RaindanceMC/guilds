package de.raindancer.modules.guilds.service;

import de.raindancer.core.testkit.TestDatabases;
import de.raindancer.core.platform.log.Log;
import de.raindancer.core.ui.effect.Effects;
import de.raindancer.core.ui.messages.Messages;
import de.raindancer.modules.guilds.GuildProgressSettings;
import de.raindancer.modules.guilds.GuildsSettings;
import de.raindancer.modules.guilds.model.Activity;
import de.raindancer.modules.guilds.model.Contract;
import de.raindancer.modules.guilds.model.Fixtures;
import de.raindancer.modules.guilds.model.Guild;
import de.raindancer.modules.guilds.model.GuildOutcome;
import de.raindancer.modules.guilds.model.XpSource;
import de.raindancer.modules.guilds.rules.ShareRule;
import de.raindancer.modules.guilds.store.GuildBook;
import de.raindancer.modules.guilds.store.GuildsDatabase;
import de.raindancer.modules.guilds.store.PausableDatabase;
import de.raindancer.modules.guilds.store.ProgressBook;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the server's threads call never asks the database and never waits for it, however long it takes to answer.
 * {@code world} stands for the thread running the world, {@code async} for the threads the database work is on.
 */
@Tag("database")
class ServerThreadTest {

    private static final UUID ALICE = Fixtures.player("alice");
    private static final long DAY = Duration.ofDays(1).toMillis();

    @TempDir
    Path folder;

    private final AtomicLong clock = new AtomicLong(1000 * DAY);
    private final ExecutorService world = Executors.newSingleThreadExecutor();
    private final ExecutorService async = Executors.newFixedThreadPool(4);
    private Thread worldThread;
    private PausableDatabase database;
    private GuildBook book;
    private ProgressBook progress;
    private XpService xp;
    private PerkService perks;
    private Guild elves;

    @BeforeEach
    void start() throws Exception {
        FakeEconomy.install();
        worldThread = world.submit(Thread::currentThread).get();
        database = new PausableDatabase(TestDatabases.open(folder.resolve("guilds.db"), GuildsDatabase.SCHEMA));
        book = new GuildBook(database, problem -> { });
        book.load();
        Server server = mock(Server.class);
        when(server.getOfflinePlayer(any(UUID.class))).thenAnswer(call -> {
            OfflinePlayer player = mock(OfflinePlayer.class);
            when(player.getUniqueId()).thenReturn(call.getArgument(0));
            when(player.getName()).thenReturn("someone");
            return player;
        });
        GuildNotifier notify = new GuildNotifier(server, new Messages(folder.resolve("messages.yml")));
        GuildsSettings settings = new GuildsSettings("0", 0, 3, 24, 2, 5, List.of(), 6, 48, 7, 30, true, false,
                1000, 1.5, 10, 3, 1, 10, 1, 2, 2, 0, 2, 250, 25, 1,
                true, "", ShareRule.Mode.CONTRIBUTION, "1000", "100", 0, 0, 2, true, "3000", List.of());
        GuildService guilds = new GuildService(book, notify, Log.of("guilds-test"), clock::get,
                who -> OptionalLong.empty(), settings);
        progress = new ProgressBook(database);
        progress.load();
        xp = new XpService(book, progress, notify, mock(Effects.class), clock::get, settings,
                GuildProgressSettings.DEFAULTS, (player, guild) -> 0);
        perks = new PerkService(book, progress, notify, TestVaults.in(database), clock::get, settings,
                GuildProgressSettings.DEFAULTS);
        xp.perks(perks);
        xp.databaseOn(async);
        xp.afterwards(world::execute);
        assertThat(guilds.found(ALICE, "Elves", "ELF")).isEqualTo(GuildOutcome.SUCCESS);
        elves = book.guildOf(ALICE).orElseThrow();
    }

    @AfterEach
    void stop() throws Exception {
        database.resume();
        async.shutdown();
        assertThat(async.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        world.shutdown();
        assertThat(world.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        database.close();
        FakeEconomy.uninstall();
    }

    /** On the world's thread, which must come back while the database hangs and must not have asked the database itself. */
    private void onWorld(Runnable task) throws Exception {
        database.forgetWhoAsked();
        Future<?> running = world.submit(task);
        try {
            running.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException waiting) {
            throw new AssertionError("the world's thread waits at " + List.of(worldThread.getStackTrace()), waiting);
        }
        worldNeverAsked();
    }

    private void worldNeverAsked() {
        assertThat(database.wasAskedBy(worldThread)).as("the world's thread asked the database").isFalse();
    }

    private static void eventually(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 1_000 && !done.getAsBoolean(); i++) {
            Thread.sleep(5);
        }
        assertThat(done.getAsBoolean()).isTrue();
    }

    private static Activity towards(Contract contract, long amount) {
        return new Activity(contract.source(), contract.what().isEmpty() ? "zombie" : contract.what(), amount);
    }

    private long paid() {
        return progress.totals(elves.id().value()).getOrDefault(XpSource.CONTRACT, 0L);
    }

    private void minute() throws Exception {
        async.submit(() -> {
            book.flush();
            progress.flush();
        }).get(10, TimeUnit.SECONDS);
        world.submit(() -> { }).get(10, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("the first thing done in a new week deals its contracts elsewhere, and still counts towards them")
    void newWeek() throws Exception {
        xp.warm(elves);
        clock.addAndGet(Duration.ofDays(7).toMillis());
        // Every guild draws the same contracts for a week, so a guild on another database tells what is coming.
        List<Contract> coming = xp.drawn(elves);
        Contract first = coming.getFirst();
        database.pause();

        onWorld(() -> {
            xp.activity(ALICE, towards(first, 1));
            xp.activity(ALICE, towards(first, 1));
        });
        database.resume();

        eventually(() -> xp.contracts(elves).stream().anyMatch(each -> each.title().equals(first.title()) && each.progress() == 2));
        minute();
        ProgressBook again = new ProgressBook(database);
        again.load();
        assertThat(again.contracts(elves.id().value(), first.week())).extracting(Contract::progress).contains(2L);
    }

    @Test
    @DisplayName("finishing a contract while the database hangs pays once it answers, once")
    void finishesLater() throws Exception {
        xp.warm(elves);
        Contract first = xp.contracts(elves).getFirst();
        database.pause();

        onWorld(() -> {
            xp.activity(ALICE, towards(first, first.goal()));
            xp.activity(ALICE, towards(first, 3));
        });
        assertThat(paid()).isZero();
        database.resume();

        eventually(() -> paid() == first.reward());
        minute();
        assertThat(paid()).isEqualTo(first.reward());
        worldNeverAsked();
    }

    @Test
    @DisplayName("a guild whose standing nobody made yet is read from memory, and gets each level's point once")
    void unknownStanding() throws Exception {
        book.update(elves.id(), guild -> guild.withXp(xp.levels().toReach(6)));
        long toNext = xp.levels().toReach(7) - xp.levels().toReach(6);
        database.pause();

        onWorld(() -> {
            Guild now = book.guildOf(ALICE).orElseThrow();
            assertThat(perks.honours(now)).isEmpty();
            assertThat(perks.vanillaXp(ALICE, 10)).isEqualTo(10);
            assertThat(perks.fallDamagePercent(ALICE)).isZero();
            assertThat(perks.standing(now).levelPoints()).isEqualTo(5);
            xp.grant(now.id(), toNext, null);
        });
        database.resume();
        // The minute's reading ahead comes between the experience counted and it being written.
        async.submit(() -> xp.warm(book.guildOf(ALICE).orElseThrow())).get(10, TimeUnit.SECONDS);
        minute();

        assertThat(perks.standing(book.guildOf(ALICE).orElseThrow()).levelPoints()).isEqualTo(6);
        ProgressBook again = new ProgressBook(database);
        again.load();
        assertThat(again.standing(elves.id().value(), () -> 0).levelPoints()).isEqualTo(6);
        worldNeverAsked();
    }

    @Test
    @DisplayName("a level reached is told on the world's thread, its point is written before that, elsewhere")
    void levelUp() throws Exception {
        xp.warm(elves);
        xp.grant(elves.id(), xp.levels().toReach(3), null);
        database.forgetWhoAsked();
        minute();
        worldNeverAsked();
        assertThat(perks.standing(elves).levelPoints()).isEqualTo(2);
    }

    @Test
    @DisplayName("experience counts while the write of the last seconds' experience hangs")
    void countsWhileWriting() throws Exception {
        xp.warm(elves);
        Contract first = xp.contracts(elves).getFirst();
        xp.activity(ALICE, towards(first, 1));
        database.pause();
        Future<?> writing = async.submit(() -> {
            book.flush();
            progress.flush();
        });
        database.awaitSomebodyWaiting();

        onWorld(() -> {
            xp.activity(ALICE, towards(first, first.goal()));
            xp.contracts(book.guildOf(ALICE).orElseThrow());
        });
        database.resume();
        writing.get(10, TimeUnit.SECONDS);
        eventually(() -> paid() == first.reward());
    }
}
