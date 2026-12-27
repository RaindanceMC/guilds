package de.raindancer.modules.guilds;

import de.raindancer.core.data.settings.SettingsStore;
import de.raindancer.core.data.sql.Database;
import de.raindancer.core.data.store.YamlStore;
import de.raindancer.core.platform.util.Scheduling;
import de.raindancer.core.social.presence.Away;
import de.raindancer.core.world.teleport.Travel;
import de.raindancer.modules.api.FlexModule;
import de.raindancer.modules.api.ModuleCommand;
import de.raindancer.modules.api.ModuleContext;
import de.raindancer.modules.api.ModuleInfo;
import de.raindancer.modules.guilds.listener.IGuildsListener;
import de.raindancer.modules.guilds.listener.PresenceListener;
import de.raindancer.modules.guilds.listener.ProgressListener;
import de.raindancer.modules.guilds.service.BankService;
import de.raindancer.modules.guilds.service.FriendlyFireService;
import de.raindancer.modules.guilds.service.GuildChatService;
import de.raindancer.modules.guilds.service.GuildNotifier;
import de.raindancer.modules.guilds.service.GuildService;
import de.raindancer.modules.guilds.service.HomeService;
import de.raindancer.modules.guilds.service.RelationService;
import de.raindancer.modules.guilds.service.XpService;
import de.raindancer.modules.guilds.store.GuildBook;
import de.raindancer.modules.guilds.store.EnchantBook;
import de.raindancer.modules.guilds.service.EnchantService;
import de.raindancer.modules.guilds.store.GuildMigration;
import de.raindancer.modules.guilds.store.VaultImport;
import de.raindancer.modules.guilds.store.VaultStore;
import de.raindancer.modules.guilds.store.GuildsDatabase;
import de.raindancer.modules.guilds.store.ProgressBook;
import de.raindancer.modules.guilds.service.PositionService;
import de.raindancer.modules.guilds.service.PerkService;
import de.raindancer.modules.guilds.listener.PerkListener;
import de.raindancer.modules.guilds.model.GuildOutcome;
import de.raindancer.modules.guilds.model.Member;
import de.raindancer.modules.guilds.model.Activity;
import de.raindancer.modules.guilds.model.XpSource;
import de.raindancer.core.social.economy.Fees;
import de.raindancer.core.world.activity.Activities;
import de.raindancer.modules.guilds.util.PermissionNodes;
import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Guilds. Membership and names live in Core's team roster, money moves through Core's economy, combat refusals
 * through Core's {@code Combat}, the tag through Core's {@code NameBadges}, chat through Core's channels and the
 * home through Core's {@code Travel} — what is here is only what a guild is.
 */
public final class GuildsModule implements FlexModule {

    private static final ModuleInfo INFO = ModuleInfo.of("guilds", "Guilds", "0.37.3")
            .describedAs("Guilds founded by players: a ladder of ranks with their own permissions, a bank with daily "
                    + "limits, levels earned by playing that unlock members, allies and a guild home, alliances and "
                    + "rivals, a skill tree of perks bought with the guild's levels, guild, officer and ally chat, and the guild's tag in "
                    + "front of every member's name")
            .by("Raindancer118");

    private GuildBook book;
    private ProgressBook progress;

    @Override
    public ModuleInfo info() {
        return INFO;
    }

    @Override
    public void enable(ModuleContext context) {
        SettingsStore<GuildsSettings> settings = context.settings(GuildsSettings.class, GuildsSettings.DEFAULTS);
        context.core().messages().defineFrom(GuildsModule.class.getResourceAsStream("messages.yml"),
                context.chat().brand()::chatPrefix);
        Server server = context.plugin().getServer();
        int registered = PermissionNodes.register(server);
        if (registered > 0) {
            context.log().info("{} permission(s) registered.", registered);
        }

        var databases = context.core().databases();
        // This server's own database first: it is where a 1.x guilds.db is brought in, and what the guilds of a
        // server that ran before the network kept. The network's one database is the one the guilds live in.
        Database own = databases.of(GuildsDatabase.NAME, GuildsDatabase.SCHEMA);
        Database database = databases.shared(GuildsDatabase.NAME, GuildsDatabase.SCHEMA);
        boolean network = context.core().network().isNetwork();
        String serverId = network ? context.core().network().serverId() : "";
        if (own != database) {
            GuildMigration.Report moved = askedElsewhere("migration", () -> GuildMigration.run(own, database, serverId,
                    problem -> context.log().warn("guilds: {}", problem), System::currentTimeMillis));
            if (moved.failed()) {
                context.log().error("This server's own guilds could not all be brought into the network's database; "
                        + "they are tried again at the next start.");
            } else if (moved.brought() > 0 || moved.left() > 0) {
                context.log().info("Guilds of this server in the network's database now: {} brought, {} left where they were.",
                        moved.brought(), moved.left());
            }
        }
        book = new GuildBook(database, problem -> context.log().warn("guilds: {}", problem));
        GuildBook loading = book;
        GuildsSettings limits = settings.current();
        offTheServerThread("load", () -> {
            // Only with the server's currency known: a rank's limit is in its minor units.
            if (de.raindancer.core.social.economy.Economies.current().isPresent()) {
                int raised = de.raindancer.modules.guilds.store.LimitMigration.run(database,
                        new de.raindancer.modules.guilds.store.LimitMigration.Limits(
                                Fees.amount("1000").minor(), Fees.amount(limits.officerLimit()).minor(),
                                Fees.amount("100").minor(), Fees.amount(limits.memberLimit()).minor()),
                        System::currentTimeMillis);
                if (raised > 0) {
                    context.log().info("{} guild rank(s) still on the old daily bank limits now have the new ones.", raised);
                }
            }
            int officers = de.raindancer.modules.guilds.store.NpcPermissionMigration.run(database, System::currentTimeMillis);
            if (officers > 0) {
                context.log().info("{} officer rank(s) of older guilds may now place the guild's attendants.", officers);
            }
            loading.load();
        });
        context.closeWith(book.connect(context.core().bus()));
        if (!book.readable()) {
            context.log().error("The guilds database could not be read. Every guild is held as it is and no change is "
                    + "accepted until it can be. Saving now would replace everybody's guilds with nobody's.");
        }
        int vaults = askedElsewhere("vault import", () -> VaultImport.run(database, loading.all(),
                owner -> new YamlStore(context.dataFolder().resolve("vaults").resolve(owner + ".yml")), serverId,
                problem -> context.log().warn("guilds: {}", problem)));
        if (vaults > 0) {
            context.log().info("{} guild vault(s) of this server are in the database now.", vaults);
        }

        SettingsStore<GuildProgressSettings> progressSettings = context.settings(GuildProgressSettings.class,
                GuildProgressSettings.DEFAULTS);
        progress = new ProgressBook(database);
        ProgressBook loadingProgress = progress;
        offTheServerThread("load", loadingProgress::load);
        context.closeWith(progress.connect(context.core().bus()));
        if (!progress.readable()) {
            context.log().error("The experience tables of the guilds database could not be read; contracts and the "
                    + "breakdown by source are held as they are until they can be.");
        }
        book.onDisband(loadingProgress::forget);

        GuildsSettings now = settings.current();
        GuildNotifier notifier = new GuildNotifier(server, context.core().messages(), () -> context.core().buttons());
        context.closeWith(notifier.network(context.core().bus(), context.core()::networkPlayers));
        GuildService guilds = new GuildService(book, notifier, context.log(), System::currentTimeMillis,
                player -> lastSeen(context, book, player), now);
        // Prime: a guild led by a member paints its tag and name before reaching the level.
        guilds.primeLeaders(who -> context.core().prime() != null
                && context.core().prime().isPrime(who, java.time.Instant.now()));
        BankService bank = new BankService(book, notifier, context.log(), System::currentTimeMillis, BankService.current(), now);
        RelationService relations = new RelationService(book, notifier, System::currentTimeMillis, now);
        PositionService positions = new PositionService(progressSettings.current());
        XpService xp = new XpService(book, progress, notifier, context.core().effects(), System::currentTimeMillis, now,
                progressSettings.current(), positions::guildmatesNear);
        progressSettings.onChange(xp::progressSettings);
        progressSettings.onChange(positions::progressSettings);
        PerkService perks = new PerkService(book, progress, notifier,
                new VaultStore(database, de.raindancer.core.data.nbt.ItemText.ofTheServer()),
                System::currentTimeMillis, now, progressSettings.current());
        xp.afterwards(task -> Scheduling.global(context.plugin(), task));
        xp.databaseOn(task -> Scheduling.async(context.plugin(), task));
        settings.onChange(perks::settings);
        progressSettings.onChange(perks::progressSettings);
        xp.perks(perks);
        perks.nearby(positions::guildmatesNear);
        guilds.onFounded(xp::warm);
        de.raindancer.core.social.presence.Playtime playtime = context.core().playtime();
        if (playtime != null) {
            guilds.playtime(playtime::activeMinutes);
        }
        long thousand = Math.max(1, Fees.amount("1000").minor());
        bank.onDeposit((player, amount) -> xp.activity(player, Activity.of(XpSource.DEPOSIT, amount.minor() / thousand)));
        Travel travel = new Travel(context.plugin(), context.core().safety(), context.core().audit());
        context.closeWith(travel::clear);
        HomeService homes = new HomeService(book, notifier, server, travel, System::currentTimeMillis, now);
        homes.network(() -> serverId, context.core()::networkTravel);
        GuildChatService chat = new GuildChatService(book, notifier, now);
        context.closeWith(chat.network(context.core().bus()));
        FriendlyFireService fire = new FriendlyFireService(book);
        for (var service : List.of(notifier, guilds, bank, relations, xp, homes, chat, fire)) {
            settings.onChange(service::settings);
        }

        chat.open();
        context.closeWith(chat::close);
        de.raindancer.modules.guilds.service.GuildSidebar sidebar =
                new de.raindancer.modules.guilds.service.GuildSidebar(book, guilds, bank::format, settings::current);
        de.raindancer.core.ui.scoreboard.SidebarSections.register(
                de.raindancer.modules.guilds.service.GuildSidebar.OWNER, "Guild", 30, sidebar::lines);
        context.closeWith(() -> de.raindancer.core.ui.scoreboard.SidebarSections.unregister(
                de.raindancer.modules.guilds.service.GuildSidebar.OWNER));
        // Screens for /screen — Core 2.10.0; on an older Core there are simply none.
        try {
            var screens = context.core().screens();
            if (screens != null) {
                new de.raindancer.modules.guilds.service.GuildScreens(book, guilds, bank::format, server)
                        .register(screens, context.plugin());
                context.closeWith(() -> de.raindancer.modules.guilds.service.GuildScreens.KINDS
                        .forEach(screens::unregister));
            }
        } catch (LinkageError olderCore) {
            context.log().info("RainsCore is older than 2.10.0: no guild screens until it is updated.");
        }
        // @TAG means a guild's members in every command that takes players: /tpahere @DAWN.
        de.raindancer.core.platform.command.PlayerGroups.register("guilds", guilds::membersByTag, guilds::tags);
        context.closeWith(() -> de.raindancer.core.platform.command.PlayerGroups.unregister("guilds"));
        // A guild as a lasting group, so a claim can belong to it (/claim guild).
        de.raindancer.core.social.team.Groups.register("guilds", guilds.groups());
        context.closeWith(() -> de.raindancer.core.social.team.Groups.unregister("guilds"));
        de.raindancer.core.social.team.Groups.registerTreasury("guilds", bank.treasury(guilds));
        context.closeWith(() -> de.raindancer.core.social.team.Groups.unregisterTreasury("guilds"));
        fire.open(context.core().combat(), context.core().messages(), context.plugin().getName());
        context.closeWith(() -> fire.close(context.core().combat(), context.core().messages(), context.plugin().getName()));

        EnchantBook enchantBook = new EnchantBook(database);
        if (!askedElsewhere("load", enchantBook::load)) {
            context.log().error("The guilds' unlocked enchantments could not be read; no enchantment counts as unlocked "
                    + "until they can be.");
        }
        context.closeWith(enchantBook.connect(context.core().bus()));
        book.onDisband(id -> Scheduling.async(context.plugin(), () -> enchantBook.forget(id)));
        EnchantService enchants = new EnchantService(book, enchantBook, bank, notifier, settings::current);
        de.raindancer.core.content.enchant.EnchantUnlocks.provide(context.plugin(), enchants);
        context.closeWith(() -> de.raindancer.core.content.enchant.EnchantUnlocks.retract(enchants));

        GuildNpcPlacing npcs = new GuildNpcPlacing(context.plugin(),
                new de.raindancer.core.data.store.YamlStore(context.dataFolder().resolve("npcs.yml")));
        npcs.load();
        book.onDisband(npcs::disbanded);
        context.listener(npcs);
        GuildsServices services = new GuildsServices(context.plugin(), server, context.core(), context.log(),
                context.core().messages(), context.chat().brand(), settings::current, book, notifier, guilds, bank,
                relations, xp, homes, chat, positions, perks, enchants, npcs);
        SettingsStore<GuildNpcSettings> npcSettings = context.settings(GuildNpcSettings.class, GuildNpcSettings.DEFAULTS);
        GuildDesks.skins(npcSettings.current());
        npcSettings.onChange(GuildDesks::skins);
        GuildDesks desks = new GuildDesks(() -> services);
        desks.offer();
        context.closeWith(desks::withdraw);
        guilds.extraMembers(perks::extraMembers);
        relations.extraAllies(perks::extraAllies);
        homes.travelPercent(perks::homeTravelPercent);
        guilds.disbandGuard(guild -> {
            GuildOutcome sealed = perks.sealForDisband(guild);
            if (sealed == GuildOutcome.VAULT_UNREADABLE) {
                context.log().error("The vault of the guild {} could not be read (plugins/…/vaults). It is held as it is: "
                        + "nothing goes in and the guild cannot be disbanded until the file is fixed.", guild.name());
            }
            return sealed;
        }, perks::unseal);
        book.onDisband(perks::forgetVault);
        // Prestige stars and the weekly crown, after the tag — its own badge, so whoever paints the tag need not know.
        de.raindancer.core.ui.identity.NameBadges.register("guild-honours", "Guild stars and crown",
                player -> settings.current().tagInNames()
                ? book.guildOf(player).flatMap(perks::honours).map(text -> net.kyori.adventure.text.Component.text(text,
                        net.kyori.adventure.text.format.NamedTextColor.GOLD))
                : java.util.Optional.empty());
        context.closeWith(() -> de.raindancer.core.ui.identity.NameBadges.unregister("guild-honours"));
        context.listener(new PerkListener(services));
        var packs = context.core().resourcePacks();
        try {
            de.raindancer.modules.guilds.store.GuildsPack.offer(context.plugin(), packs);
            context.closeWith(() -> de.raindancer.modules.guilds.store.GuildsPack.withdraw(packs));
        } catch (java.io.IOException unwritable) {
            context.log().warn("The guild skill tree's looks could not be written out ({}); it shows in Core's.",
                    unwritable.getMessage());
        }
        ProgressListener progress = new ProgressListener(services);
        context.listener(progress);
        Object listening = Activities.listen(context.plugin(), progress::heard);
        context.closeWith(() -> Activities.stop(listening));
        context.listener(new PresenceListener(services, List.<IGuildsListener>of(progress)));

        var flush = Scheduling.asyncTimer(context.plugin(), 2, 2, task -> {
            book.flush();
            loadingProgress.flush();
        });
        var perkEffects = Scheduling.globalTimer(context.plugin(), 200L, 200L, task -> {
            for (Player online : server.getOnlinePlayers()) {
                Scheduling.entity(context.plugin(), online, () -> perks.refreshEffects(online));
            }
        });
        if (perkEffects != null) {
            context.closeWith(perkEffects::cancel);
        }
        var looking = Scheduling.globalTimer(context.plugin(), 100L, 100L, task -> {
            for (Player online : server.getOnlinePlayers()) {
                Scheduling.entity(context.plugin(), online, () -> positions.saw(online.getUniqueId(),
                        online.getWorld().getName(), online.getLocation().getX(), online.getLocation().getZ()));
            }
        });
        if (looking != null) {
            context.closeWith(looking::cancel);
        }
        if (flush != null) {
            context.closeWith(flush::cancel);
        }
        Scheduling.async(context.plugin(), () -> book.all().forEach(xp::warm));
        AtomicInteger minutes = new AtomicInteger();
        var minute = Scheduling.globalTimer(context.plugin(), 20L * 60, 20L * 60, task -> {
            for (Player online : server.getOnlinePlayers()) {
                book.seen(online.getUniqueId(), System.currentTimeMillis());
                if (!Away.isAway(online.getUniqueId())) {
                    xp.activity(online.getUniqueId(), Activity.of(XpSource.PLAY, 1));
                }
            }
            boolean hourly = minutes.incrementAndGet() % 60 == 0;
            // All of it reads and writes the database: never inside a tick.
            Scheduling.async(context.plugin(), () -> {
                book.expire(System.currentTimeMillis());
                // A new week's contracts, a standing never made: read here, not by the first thing a member does.
                book.all().forEach(xp::warm);
                try {
                    perks.settle();
                } catch (RuntimeException failed) {
                    context.log().error(failed, "Settling the week's crown failed; tried again in a minute.");
                }
                if (hourly) {
                    try {
                        guilds.succeed();
                    } catch (RuntimeException failed) {
                        context.log().error(failed, "Handing over guilds of long-gone leaders failed; tried again in an hour.");
                    }
                }
            });
        });
        if (minute != null) {
            context.closeWith(minute::cancel);
        }
        context.closeWith(() -> offTheServerThread("save", () -> {
            loading.flush();
            loadingProgress.flush();
        }));
        GuildsCommands.ready(services);
        context.log().info("Guilds are up: {} guild(s).", book.count());
    }

    /**
     * When somebody was last on anywhere on the network: now for anybody online on any server, otherwise the
     * latest of this server's record and the guild's own (which every server keeps up for its players); empty
     * when nobody knows.
     */
    private static OptionalLong lastSeen(ModuleContext context, GuildBook book, UUID player) {
        Server server = context.plugin().getServer();
        if (server.getPlayer(player) != null
                || context.core().networkPlayers().flatMap(players -> players.where(player, true)).isPresent()) {
            return OptionalLong.of(System.currentTimeMillis());
        }
        long here = server.getOfflinePlayer(player).getLastSeen();
        long shared = book.guildOf(player).flatMap(guild -> guild.member(player)).map(Member::seen).orElse(0L);
        long seen = Math.max(here, shared);
        return seen > 0 ? OptionalLong.of(seen) : OptionalLong.empty();
    }

    @Override
    public List<ModuleCommand> commands() {
        return GuildsCommands.declared();
    }

    @Override
    public void disable() {
        GuildsCommands.stopped();
        GuildBook closing = book;
        ProgressBook closingProgress = progress;
        offTheServerThread("save", () -> {
            if (closing != null) {
                closing.flush();
            }
            if (closingProgress != null) {
                closingProgress.flush();
            }
        });
    }

    /**
     * Runs database work on a thread of its own and waits for it. Only for start and stop, where the server
     * has to wait anyway — but a read on the thread running the world is what Core flags, rightly, since
     * the same habit anywhere else is a stall every player feels.
     */
    private static void offTheServerThread(String what, Runnable work) {
        Thread worker = new Thread(work, "RainsGuilds " + what);
        worker.start();
        try {
            worker.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The same for work that answers something; its failure is the start's failure. */
    private static <T> T askedElsewhere(String what, Supplier<T> work) {
        FutureTask<T> task = new FutureTask<>(work::get);
        new Thread(task, "RainsGuilds " + what).start();
        try {
            return task.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted during the guilds' " + what, interrupted);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("the guilds' " + what + " failed", failed.getCause());
        }
    }
}
