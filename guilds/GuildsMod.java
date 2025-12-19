package com.guilds;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.StringUtil;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.SimpleChannel;
import net.minecraftforge.network.NetworkRegistry;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@Mod(GuildsMod.MODID)
public class GuildsMod {
    public static final String MODID = "guildcraft";

    // ===== Config-ish constants (keep simple; move to Forge config later) =====
    public static final int MAX_MEMBERS_DEFAULT = 20;
    public static final int DESC_MAX = 120;
    public static final int INVITE_EXPIRE_MINUTES = 30;

    // ===== Networking =====
    private static final String PROTOCOL = "1";
    public static final SimpleChannel NET = NetworkRegistry.ChannelBuilder
            .named(new ResourceLocation(MODID, "main"))
            .clientAcceptedVersions(PROTOCOL::equals)
            .serverAcceptedVersions(PROTOCOL::equals)
            .networkProtocolVersion(() -> PROTOCOL)
            .simpleChannel();

    private static int pktId = 0;

    public GuildsMod() {
        MinecraftForge.EVENT_BUS.register(this);
        registerPackets();
    }

    private void registerPackets() {
        NET.registerMessage(pktId++, C2S_RequestGuildList.class, C2S_RequestGuildList::encode, C2S_RequestGuildList::decode, C2S_RequestGuildList::handle);
        NET.registerMessage(pktId++, S2C_GuildListData.class, S2C_GuildListData::encode, S2C_GuildListData::decode, S2C_GuildListData::handle);
        NET.registerMessage(pktId++, C2S_RequestGuildInfo.class, C2S_RequestGuildInfo::encode, C2S_RequestGuildInfo::decode, C2S_RequestGuildInfo::handle);
        NET.registerMessage(pktId++, S2C_GuildInfoData.class, S2C_GuildInfoData::encode, S2C_GuildInfoData::decode, S2C_GuildInfoData::handle);
        NET.registerMessage(pktId++, C2S_JoinOpenGuild.class, C2S_JoinOpenGuild::encode, C2S_JoinOpenGuild::decode, C2S_JoinOpenGuild::handle);
    }

    // ===== Events =====

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent e) {
        registerCommands(e.getDispatcher());
    }

    // Guild chat: if player has guild chat enabled, route message to guild members and suppress global.
    @SubscribeEvent
    public void onServerChat(ServerChatEvent e) {
        ServerPlayer sp = e.getPlayer();
        GuildManager gm = GuildManager.get(sp.server);
        UUID gid = gm.getPlayerGuild(sp.getUUID());
        if (gid == null) return;

        Guild g = gm.guilds.get(gid);
        if (g == null) return;

        MemberData md = g.members.get(sp.getUUID());
        if (md == null || !md.guildChatEnabled) return;

        Component msg = Component.literal("[G] ")
                .withStyle(ChatFormatting.DARK_AQUA)
                .append(Component.literal("[" + md.rank.display + "] ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(sp.getName().getString() + ": ").withStyle(ChatFormatting.WHITE))
                .append(Component.literal(e.getMessage().getString()).withStyle(ChatFormatting.AQUA));

        gm.broadcastToGuild(sp.server, g, msg);
        e.setCanceled(true);
    }

    // Friendly fire: cancel damage between same-guild players.
    @SubscribeEvent
    public void onHurt(LivingHurtEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;

        DamageSource src = e.getSource();
        Entity direct = src.getDirectEntity();
        Entity attacker = src.getEntity(); // can be player for melee, may be null

        Player pAttacker = null;
        if (attacker instanceof Player) pAttacker = (Player) attacker;
        else if (direct instanceof Player) pAttacker = (Player) direct;

        if (pAttacker == null) return;

        if (!(victim instanceof ServerPlayer sv) || !(pAttacker instanceof ServerPlayer sa)) return;

        GuildManager gm = GuildManager.get(sa.server);
        UUID g1 = gm.getPlayerGuild(sa.getUUID());
        UUID g2 = gm.getPlayerGuild(sv.getUUID());
        if (g1 != null && g1.equals(g2)) {
            e.setCanceled(true);
        }
    }

    // ===== Commands =====

    private void registerCommands(CommandDispatcher<CommandSourceStack> d) {
        // root: /guild ...
        var root = Commands.literal("guild")
                .then(Commands.literal("create")
                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                .executes(ctx -> cmdCreate(ctx.getSource(), StringArgumentType.getString(ctx, "name")))))
                .then(Commands.literal("list").executes(ctx -> cmdList(ctx.getSource())))
                .then(Commands.literal("info").executes(ctx -> cmdInfo(ctx.getSource())))
                .then(Commands.literal("chat").executes(ctx -> cmdToggleChat(ctx.getSource())))
                .then(Commands.literal("status")
                        .then(Commands.literal("open").executes(ctx -> cmdSetStatus(ctx.getSource(), GuildStatus.OPEN)))
                        .then(Commands.literal("invite").executes(ctx -> cmdSetStatus(ctx.getSource(), GuildStatus.INVITE_ONLY)))
                        .then(Commands.literal("closed").executes(ctx -> cmdSetStatus(ctx.getSource(), GuildStatus.CLOSED))))
                .then(Commands.literal("invite")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> cmdInvite(ctx.getSource(), StringArgumentType.getString(ctx, "player")))))
                .then(Commands.literal("invites").executes(ctx -> cmdInvites(ctx.getSource())))
                .then(Commands.literal("accept")
                        .then(Commands.argument("guild", StringArgumentType.greedyString())
                                .executes(ctx -> cmdAccept(ctx.getSource(), StringArgumentType.getString(ctx, "guild")))))
                .then(Commands.literal("decline")
                        .then(Commands.argument("guild", StringArgumentType.greedyString())
                                .executes(ctx -> cmdDecline(ctx.getSource(), StringArgumentType.getString(ctx, "guild")))))
                .then(Commands.literal("leave").executes(ctx -> cmdLeave(ctx.getSource())))
                .then(Commands.literal("disband").executes(ctx -> cmdDisband(ctx.getSource())));

        d.register(root);
        // alias: /g -> same
        d.register(Commands.literal("g").redirect(root.build()));
    }

    private int cmdList(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        // open client screen, then request list from server
        NET.send(PacketDistributor.PLAYER.with(() -> sp), new S2C_GuildListData(Collections.emptyList(), true));
        return 1;
    }

    private int cmdInfo(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        // open client screen, client will request info
        NET.send(PacketDistributor.PLAYER.with(() -> sp), new S2C_GuildInfoData(S2C_GuildInfoData.emptyOpen()));
        return 1;
    }

    private int cmdToggleChat(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.getPlayersGuild(sp.getUUID());
        if (g == null) {
            src.sendFailure(Component.literal("You are not in a guild."));
            return 0;
        }
        MemberData md = g.members.get(sp.getUUID());
        md.guildChatEnabled = !md.guildChatEnabled;
        gm.setDirty();
        src.sendSuccess(() -> Component.literal("Guild chat: " + (md.guildChatEnabled ? "ON" : "OFF")), false);
        return 1;
    }

    private int cmdSetStatus(CommandSourceStack src, GuildStatus status) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.getPlayersGuild(sp.getUUID());
        if (g == null) { src.sendFailure(Component.literal("You are not in a guild.")); return 0; }
        if (!gm.hasPerm(sp.getUUID(), g, Perm.SET_STATUS)) { src.sendFailure(Component.literal("No permission.")); return 0; }

        g.status = status;
        gm.setDirty();
        src.sendSuccess(() -> Component.literal("Guild status set to " + status.name()), false);
        return 1;
    }

    private int cmdInvite(CommandSourceStack src, String playerName) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.getPlayersGuild(sp.getUUID());
        if (g == null) { src.sendFailure(Component.literal("You are not in a guild.")); return 0; }
        if (!gm.hasPerm(sp.getUUID(), g, Perm.INVITE)) { src.sendFailure(Component.literal("No permission.")); return 0; }

        ServerPlayer target = sp.server.getPlayerList().getPlayerByName(playerName);
        if (target == null) { src.sendFailure(Component.literal("Player not found (must be online).")); return 0; }
        if (gm.getPlayerGuild(target.getUUID()) != null) { src.sendFailure(Component.literal("That player is already in a guild.")); return 0; }
        if (g.members.size() >= g.maxMembers) { src.sendFailure(Component.literal("Guild is full.")); return 0; }

        g.invites.put(target.getUUID(), System.currentTimeMillis() + (INVITE_EXPIRE_MINUTES * 60_000L));
        gm.setDirty();

        src.sendSuccess(() -> Component.literal("Invited " + target.getName().getString()), false);
        target.sendSystemMessage(Component.literal("You were invited to join ").append(g.coloredName()).append(Component.literal(". Use /guild invites")));
        return 1;
    }

    private int cmdInvites(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        List<Component> lines = new ArrayList<>();

        long now = System.currentTimeMillis();
        for (Guild g : gm.guilds.values()) {
            Long exp = g.invites.get(sp.getUUID());
            if (exp != null && exp > now) {
                lines.add(Component.literal("- ").append(g.coloredName()).append(Component.literal(" (use /guild accept " + g.name + ")")));
            }
        }
        if (lines.isEmpty()) {
            src.sendSuccess(() -> Component.literal("No pending invites."), false);
            return 1;
        }
        src.sendSuccess(() -> Component.literal("Invites:"), false);
        for (Component c : lines) src.sendSuccess(() -> c, false);
        return 1;
    }

    private int cmdAccept(CommandSourceStack src, String guildName) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        if (gm.getPlayerGuild(sp.getUUID()) != null) { src.sendFailure(Component.literal("You are already in a guild.")); return 0; }

        Guild g = gm.findByName(guildName);
        if (g == null) { src.sendFailure(Component.literal("Guild not found.")); return 0; }

        long now = System.currentTimeMillis();
        Long exp = g.invites.get(sp.getUUID());
        if (exp == null || exp <= now) { src.sendFailure(Component.literal("No valid invite.")); return 0; }
        if (g.members.size() >= g.maxMembers) { src.sendFailure(Component.literal("Guild is full.")); return 0; }

        g.invites.remove(sp.getUUID());
        g.members.put(sp.getUUID(), new MemberData(MemberRank.RECRUIT, false));
        gm.playerToGuild.put(sp.getUUID(), g.id);
        gm.setDirty();

        src.sendSuccess(() -> Component.literal("Joined ").append(g.coloredName()), false);
        gm.broadcastToGuild(sp.server, g, Component.literal(sp.getName().getString() + " joined the guild."));
        return 1;
    }

    private int cmdDecline(CommandSourceStack src, String guildName) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.findByName(guildName);
        if (g == null) { src.sendFailure(Component.literal("Guild not found.")); return 0; }
        g.invites.remove(sp.getUUID());
        gm.setDirty();
        src.sendSuccess(() -> Component.literal("Declined invite from " + g.name), false);
        return 1;
    }

    private int cmdLeave(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.getPlayersGuild(sp.getUUID());
        if (g == null) { src.sendFailure(Component.literal("You are not in a guild.")); return 0; }
        if (g.owner.equals(sp.getUUID())) { src.sendFailure(Component.literal("Owner cannot leave. Transfer ownership or disband.")); return 0; }

        g.members.remove(sp.getUUID());
        gm.playerToGuild.remove(sp.getUUID());
        gm.setDirty();

        src.sendSuccess(() -> Component.literal("Left guild " + g.name), false);
        gm.broadcastToGuild(sp.server, g, Component.literal(sp.getName().getString() + " left the guild."));
        return 1;
    }

    private int cmdDisband(CommandSourceStack src) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);
        Guild g = gm.getPlayersGuild(sp.getUUID());
        if (g == null) { src.sendFailure(Component.literal("You are not in a guild.")); return 0; }
        if (!g.owner.equals(sp.getUUID())) { src.sendFailure(Component.literal("Only the owner can disband.")); return 0; }

        gm.disbandGuild(sp.server, g);
        src.sendSuccess(() -> Component.literal("Guild disbanded."), false);
        return 1;
    }

    private int cmdCreate(CommandSourceStack src, String nameRaw) {
        if (!(src.getPlayer() instanceof ServerPlayer sp)) return 0;
        GuildManager gm = GuildManager.get(sp.server);

        String name = nameRaw.trim();
        if (StringUtil.isNullOrEmpty(name) || name.length() > 24) {
            src.sendFailure(Component.literal("Invalid name (1-24 chars)."));
            return 0;
        }
        if (gm.getPlayerGuild(sp.getUUID()) != null) {
            src.sendFailure(Component.literal("You are already in a guild."));
            return 0;
        }
        if (gm.findByName(name) != null) {
            src.sendFailure(Component.literal("That guild name is taken."));
            return 0;
        }

        gm.startCreateFlow(sp, name);
        src.sendSuccess(() -> Component.literal("Choose a color: red, blue, green, yellow, purple, aqua, white, gray"), false);
        src.sendSuccess(() -> Component.literal("Type: <color> in chat."), false);
        return 1;
    }

    // ===== Server-side state manager (SavedData) =====
    public static class GuildManager extends SavedData {
        private static final String DATA_NAME = MODID + "_guilds";

        // guildId -> guild
        final Map<UUID, Guild> guilds = new ConcurrentHashMap<>();
        // player -> guildId
        final Map<UUID, UUID> playerToGuild = new ConcurrentHashMap<>();

        // create flow: player -> pending create
        final Map<UUID, PendingCreate> pendingCreate = new ConcurrentHashMap<>();

        public static GuildManager get(MinecraftServer server) {
            ServerLevel level = server.overworld();
            return level.getDataStorage().computeIfAbsent(GuildManager::load, GuildManager::new, DATA_NAME);
        }

        public GuildManager() {}

        public static GuildManager load(CompoundTag tag) {
            GuildManager gm = new GuildManager();

            ListTag guildList = tag.getList("guilds", 10);
            for (int i = 0; i < guildList.size(); i++) {
                CompoundTag gt = guildList.getCompound(i);
                Guild g = Guild.fromNbt(gt);
                gm.guilds.put(g.id, g);
            }

            // rebuild playerToGuild from members
            for (Guild g : gm.guilds.values()) {
                for (UUID pid : g.members.keySet()) {
                    gm.playerToGuild.put(pid, g.id);
                }
            }

            return gm;
        }

        @Override
        public CompoundTag save(CompoundTag tag) {
            ListTag guildList = new ListTag();
            for (Guild g : guilds.values()) {
                guildList.add(g.toNbt());
            }
            tag.put("guilds", guildList);
            return tag;
        }

        void setDirty() { super.setDirty(); }

        UUID getPlayerGuild(UUID player) { return playerToGuild.get(player); }

        Guild getPlayersGuild(UUID player) {
            UUID gid = playerToGuild.get(player);
            return gid == null ? null : guilds.get(gid);
        }

        Guild findByName(String name) {
            String n = name.trim().toLowerCase(Locale.ROOT);
            for (Guild g : guilds.values()) {
                if (g.name.toLowerCase(Locale.ROOT).equals(n)) return g;
            }
            return null;
        }

        void broadcastToGuild(MinecraftServer server, Guild g, Component msg) {
            for (UUID pid : g.members.keySet()) {
                ServerPlayer p = server.getPlayerList().getPlayer(pid);
                if (p != null) p.sendSystemMessage(msg);
            }
        }

        boolean hasPerm(UUID player, Guild g, Perm perm) {
            if (g.owner.equals(player)) return true;
            MemberData md = g.members.get(player);
            if (md == null) return false;
            return perm.allowed(md.rank);
        }

        void disbandGuild(MinecraftServer server, Guild g) {
            broadcastToGuild(server, g, Component.literal("Guild disbanded."));
            for (UUID pid : new ArrayList<>(g.members.keySet())) {
                playerToGuild.remove(pid);
            }
            guilds.remove(g.id);
            setDirty();
        }

        // ===== Create flow via chat interception (simple, no extra files) =====
        void startCreateFlow(ServerPlayer sp, String name) {
            pendingCreate.put(sp.getUUID(), new PendingCreate(name));
        }

        // Call from chat hook in your modpack if needed; here we piggyback on ServerChatEvent via check below
        // We already use ServerChatEvent for guild chat. We also parse create flow before guild chat logic runs:
        @SubscribeEvent
        public static void onChatCreateFlow(ServerChatEvent e) {
            ServerPlayer sp = e.getPlayer();
            GuildManager gm = GuildManager.get(sp.server);
            PendingCreate pc = gm.pendingCreate.get(sp.getUUID());
            if (pc == null) return;

            String msg = e.getMessage().getString().trim();

            // step 1: color
            if (pc.color == null) {
                ChatFormatting fmt = parseColor(msg);
                if (fmt == null) {
                    sp.sendSystemMessage(Component.literal("Invalid color. Try: red, blue, green, yellow, purple, aqua, white, gray"));
                    e.setCanceled(true);
                    return;
                }
                pc.color = fmt;
                sp.sendSystemMessage(Component.literal("Now type a description (max " + DESC_MAX + " chars)."));
                e.setCanceled(true);
                return;
            }

            // step 2: description
            String desc = msg;
            if (desc.length() > DESC_MAX) desc = desc.substring(0, DESC_MAX);
            pc.description = desc;

            // finalize create
            if (gm.findByName(pc.name) != null) {
                sp.sendSystemMessage(Component.literal("That guild name was taken. Try /guild create <name> again."));
                gm.pendingCreate.remove(sp.getUUID());
                e.setCanceled(true);
                return;
            }

            Guild g = new Guild(UUID.randomUUID(), pc.name, pc.color, pc.description, GuildStatus.INVITE_ONLY, MAX_MEMBERS_DEFAULT, sp.getUUID());
            g.members.put(sp.getUUID(), new MemberData(MemberRank.OWNER, false));
            gm.guilds.put(g.id, g);
            gm.playerToGuild.put(sp.getUUID(), g.id);
            gm.pendingCreate.remove(sp.getUUID());
            gm.setDirty();

            sp.sendSystemMessage(Component.literal("Created guild ").append(g.coloredName()));
            e.setCanceled(true);
        }

        static ChatFormatting parseColor(String s) {
            return switch (s.toLowerCase(Locale.ROOT)) {
                case "red" -> ChatFormatting.RED;
                case "blue" -> ChatFormatting.BLUE;
                case "green" -> ChatFormatting.GREEN;
                case "yellow" -> ChatFormatting.YELLOW;
                case "purple" -> ChatFormatting.DARK_PURPLE;
                case "aqua" -> ChatFormatting.AQUA;
                case "white" -> ChatFormatting.WHITE;
                case "gray", "grey" -> ChatFormatting.GRAY;
                default -> null;
            };
        }
    }

    // ===== Data types =====
    public enum GuildStatus { CLOSED, INVITE_ONLY, OPEN }

    public enum MemberRank {
        OWNER("Owner"),
        OFFICER("Officer"),
        VETERAN("Veteran"),
        MEMBER("Member"),
        RECRUIT("Recruit");

        public final String display;
        MemberRank(String d) { this.display = d; }
    }

    public enum Perm {
        INVITE(rank -> rank == MemberRank.OFFICER || rank == MemberRank.OWNER),
        SET_STATUS(rank -> rank == MemberRank.OFFICER || rank == MemberRank.OWNER);

        interface Rule { boolean ok(MemberRank r); }
        private final Rule rule;
        Perm(Rule r) { this.rule = r; }
        boolean allowed(MemberRank r) { return rule.ok(r); }
    }

    public static class MemberData {
        public MemberRank rank;
        public boolean guildChatEnabled;
        public MemberData(MemberRank rank, boolean guildChatEnabled) {
            this.rank = rank;
            this.guildChatEnabled = guildChatEnabled;
        }

        CompoundTag toNbt() {
            CompoundTag t = new CompoundTag();
            t.putString("rank", rank.name());
            t.putBoolean("chat", guildChatEnabled);
            return t;
        }

        static MemberData fromNbt(CompoundTag t) {
            MemberRank r = MemberRank.valueOf(t.getString("rank"));
            boolean c = t.getBoolean("chat");
            return new MemberData(r, c);
        }
    }

    public static class Guild {
        public final UUID id;
        public String name;
        public ChatFormatting color;
        public String description;
        public GuildStatus status;
        public int maxMembers;
        public UUID owner;

        public final Map<UUID, MemberData> members = new HashMap<>();
        public final Map<UUID, Long> invites = new HashMap<>();

        public Guild(UUID id, String name, ChatFormatting color, String description, GuildStatus status, int maxMembers, UUID owner) {
            this.id = id;
            this.name = name;
            this.color = color;
            this.description = description;
            this.status = status;
            this.maxMembers = maxMembers;
            this.owner = owner;
        }

        public Component coloredName() {
            return Component.literal(name).withStyle(color);
        }

        boolean isJoinableOpen() {
            return status == GuildStatus.OPEN && members.size() < maxMembers;
        }

        CompoundTag toNbt() {
            CompoundTag t = new CompoundTag();
            t.putUUID("id", id);
            t.putString("name", name);
            t.putString("color", color.getName());
            t.putString("desc", description == null ? "" : description);
            t.putString("status", status.name());
            t.putInt("max", maxMembers);
            t.putUUID("owner", owner);

            CompoundTag mem = new CompoundTag();
            for (var e : members.entrySet()) {
                mem.put(e.getKey().toString(), e.getValue().toNbt());
            }
            t.put("members", mem);

            // invites
            CompoundTag inv = new CompoundTag();
            for (var e : invites.entrySet()) {
                inv.putLong(e.getKey().toString(), e.getValue());
            }
            t.put("invites", inv);

            return t;
        }

        static Guild fromNbt(CompoundTag t) {
            UUID id = t.getUUID("id");
            String name = t.getString("name");
            ChatFormatting color = ChatFormatting.getByName(t.getString("color"));
            if (color == null) color = ChatFormatting.WHITE;
            String desc = t.getString("desc");
            GuildStatus status = GuildStatus.valueOf(t.getString("status"));
            int max = t.getInt("max");
            UUID owner = t.getUUID("owner");

            Guild g = new Guild(id, name, color, desc, status, max, owner);

            CompoundTag mem = t.getCompound("members");
            for (String k : mem.getAllKeys()) {
                UUID pid = UUID.fromString(k);
                g.members.put(pid, MemberData.fromNbt(mem.getCompound(k)));
            }

            CompoundTag inv = t.getCompound("invites");
            for (String k : inv.getAllKeys()) {
                g.invites.put(UUID.fromString(k), inv.getLong(k));
            }

            return g;
        }
    }

    public static class PendingCreate {
        public final String name;
        public ChatFormatting color;
        public String description;
        public PendingCreate(String name) { this.name = name; }
    }

    // ===== Packets =====

    // Client -> Server: request list data
    public static class C2S_RequestGuildList {
        public C2S_RequestGuildList() {}
        static void encode(C2S_RequestGuildList m, FriendlyByteBuf b) {}
        static C2S_RequestGuildList decode(FriendlyByteBuf b) { return new C2S_RequestGuildList(); }
        static void handle(C2S_RequestGuildList m, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer sp = ctx.get().getSender();
                if (sp == null) return;
                GuildManager gm = GuildManager.get(sp.server);

                List<S2C_GuildListData.Entry> entries = new ArrayList<>();
                for (Guild g : gm.guilds.values()) {
                    entries.add(S2C_GuildListData.Entry.from(sp.server, g));
                }

                // sort: members desc, then joinable first
                entries.sort((a, b) -> {
                    int mc = Integer.compare(b.memberCount, a.memberCount);
                    if (mc != 0) return mc;
                    // joinable true first
                    return Boolean.compare(b.joinable, a.joinable);
                });

                NET.send(PacketDistributor.PLAYER.with(() -> sp), new S2C_GuildListData(entries, false));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    // Server -> Client: list data + (optional) open screen
    public static class S2C_GuildListData {
        public final List<Entry> entries;
        public final boolean openScreen;
        public S2C_GuildListData(List<Entry> entries, boolean openScreen) {
            this.entries = entries;
            this.openScreen = openScreen;
        }

        public static class Entry {
            public UUID id;
            public String name;
            public String ownerName;
            public String desc;
            public String colorName;
            public String status;
            public int memberCount;
            public int maxMembers;
            public boolean joinable;

            static Entry from(MinecraftServer server, Guild g) {
                Entry e = new Entry();
                e.id = g.id;
                e.name = g.name;
                e.colorName = g.color.getName();
                e.status = g.status.name();
                e.memberCount = g.members.size();
                e.maxMembers = g.maxMembers;
                e.joinable = g.isJoinableOpen();
                e.desc = g.description == null ? "" : g.description;

                var prof = server.getProfileCache();
                e.ownerName = prof.get(g.owner).map(p -> p.getName()).orElse("Unknown");
                return e;
            }
        }

        static void encode(S2C_GuildListData m, FriendlyByteBuf b) {
            b.writeBoolean(m.openScreen);
            b.writeVarInt(m.entries.size());
            for (Entry e : m.entries) {
                b.writeUUID(e.id);
                b.writeUtf(e.name);
                b.writeUtf(e.ownerName);
                b.writeUtf(e.desc);
                b.writeUtf(e.colorName);
                b.writeUtf(e.status);
                b.writeVarInt(e.memberCount);
                b.writeVarInt(e.maxMembers);
                b.writeBoolean(e.joinable);
            }
        }

        static S2C_GuildListData decode(FriendlyByteBuf b) {
            boolean open = b.readBoolean();
            int n = b.readVarInt();
            List<Entry> list = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                Entry e = new Entry();
                e.id = b.readUUID();
                e.name = b.readUtf();
                e.ownerName = b.readUtf();
                e.desc = b.readUtf();
                e.colorName = b.readUtf();
                e.status = b.readUtf();
                e.memberCount = b.readVarInt();
                e.maxMembers = b.readVarInt();
                e.joinable = b.readBoolean();
                list.add(e);
            }
            return new S2C_GuildListData(list, open);
        }

        static void handle(S2C_GuildListData m, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> ClientBridge.onGuildListData(m));
            ctx.get().setPacketHandled(true);
        }
    }

    // Client -> Server: join an OPEN guild from GUI
    public static class C2S_JoinOpenGuild {
        public final UUID guildId;
        public C2S_JoinOpenGuild(UUID guildId) { this.guildId = guildId; }

        static void encode(C2S_JoinOpenGuild m, FriendlyByteBuf b) { b.writeUUID(m.guildId); }
        static C2S_JoinOpenGuild decode(FriendlyByteBuf b) { return new C2S_JoinOpenGuild(b.readUUID()); }

        static void handle(C2S_JoinOpenGuild m, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer sp = ctx.get().getSender();
                if (sp == null) return;
                GuildManager gm = GuildManager.get(sp.server);
                if (gm.getPlayerGuild(sp.getUUID()) != null) {
                    sp.sendSystemMessage(Component.literal("You are already in a guild."));
                    return;
                }
                Guild g = gm.guilds.get(m.guildId);
                if (g == null) { sp.sendSystemMessage(Component.literal("Guild not found.")); return; }
                if (g.status != GuildStatus.OPEN) { sp.sendSystemMessage(Component.literal("That guild is not open.")); return; }
                if (g.members.size() >= g.maxMembers) { sp.sendSystemMessage(Component.literal("Guild is full.")); return; }

                g.members.put(sp.getUUID(), new MemberData(MemberRank.RECRUIT, false));
                gm.playerToGuild.put(sp.getUUID(), g.id);
                gm.setDirty();
                sp.sendSystemMessage(Component.literal("Joined ").append(g.coloredName()));
                gm.broadcastToGuild(sp.server, g, Component.literal(sp.getName().getString() + " joined the guild."));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    // Client -> Server: request info for current guild
    public static class C2S_RequestGuildInfo {
        public C2S_RequestGuildInfo() {}
        static void encode(C2S_RequestGuildInfo m, FriendlyByteBuf b) {}
        static C2S_RequestGuildInfo decode(FriendlyByteBuf b) { return new C2S_RequestGuildInfo(); }

        static void handle(C2S_RequestGuildInfo m, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer sp = ctx.get().getSender();
                if (sp == null) return;
                GuildManager gm = GuildManager.get(sp.server);
                Guild g = gm.getPlayersGuild(sp.getUUID());
                NET.send(PacketDistributor.PLAYER.with(() -> sp), new S2C_GuildInfoData(S2C_GuildInfoData.from(sp.server, sp.getUUID(), g)));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    // Server -> Client: info data + open screen
    public static class S2C_GuildInfoData {
        public final boolean openScreen;
        public final boolean inGuild;
        public final String name, colorName, desc, status;
        public final int memberCount, maxMembers;
        public final String yourRank;
        public final List<MemberLine> members;

        public S2C_GuildInfoData(S2C_GuildInfoData data) {
            this.openScreen = true;
            this.inGuild = data.inGuild;
            this.name = data.name;
            this.colorName = data.colorName;
            this.desc = data.desc;
            this.status = data.status;
            this.memberCount = data.memberCount;
            this.maxMembers = data.maxMembers;
            this.yourRank = data.yourRank;
            this.members = data.members;
        }

        public S2C_GuildInfoData(boolean openScreen, boolean inGuild, String name, String colorName, String desc, String status,
                                int memberCount, int maxMembers, String yourRank, List<MemberLine> members) {
            this.openScreen = openScreen;
            this.inGuild = inGuild;
            this.name = name;
            this.colorName = colorName;
            this.desc = desc;
            this.status = status;
            this.memberCount = memberCount;
            this.maxMembers = maxMembers;
            this.yourRank = yourRank;
            this.members = members;
        }

        static S2C_GuildInfoData emptyOpen() {
            return new S2C_GuildInfoData(true, false, "", "white", "", "CLOSED", 0, 0, "", Collections.emptyList());
        }

        static S2C_GuildInfoData from(MinecraftServer server, UUID you, Guild g) {
            if (g == null) return new S2C_GuildInfoData(false, false, "", "white", "", "CLOSED", 0, 0, "", Collections.emptyList());

            String yourRank = g.owner.equals(you) ? "Owner" : Optional.ofNullable(g.members.get(you)).map(md -> md.rank.display).orElse("Member");

            List<MemberLine> lines = new ArrayList<>();
            for (var e : g.members.entrySet()) {
                UUID pid = e.getKey();
                MemberData md = e.getValue();
                String pname = server.getProfileCache().get(pid).map(p -> p.getName()).orElse("Unknown");
                lines.add(new MemberLine(pname, md.rank.display));
            }
            lines.sort(Comparator.comparing(a -> a.name.toLowerCase(Locale.ROOT)));

            return new S2C_GuildInfoData(false, true, g.name, g.color.getName(), g.description, g.status.name(), g.members.size(), g.maxMembers, yourRank, lines);
        }

        public static class MemberLine {
            public final String name;
            public final String rank;
            public MemberLine(String name, String rank) { this.name = name; this.rank = rank; }
        }

        static void encode(S2C_GuildInfoData m, FriendlyByteBuf b) {
            b.writeBoolean(m.openScreen);
            b.writeBoolean(m.inGuild);
            b.writeUtf(m.name);
            b.writeUtf(m.colorName);
            b.writeUtf(m.desc);
            b.writeUtf(m.status);
            b.writeVarInt(m.memberCount);
            b.writeVarInt(m.maxMembers);
            b.writeUtf(m.yourRank);

            b.writeVarInt(m.members.size());
            for (MemberLine ml : m.members) {
                b.writeUtf(ml.name);
                b.writeUtf(ml.rank);
            }
        }

        static S2C_GuildInfoData decode(FriendlyByteBuf b) {
            boolean open = b.readBoolean();
            boolean in = b.readBoolean();
            String name = b.readUtf();
            String color = b.readUtf();
            String desc = b.readUtf();
            String status = b.readUtf();
            int mc = b.readVarInt();
            int mx = b.readVarInt();
            String yr = b.readUtf();
            int n = b.readVarInt();
            List<MemberLine> mem = new ArrayList<>(n);
            for (int i = 0; i < n; i++) mem.add(new MemberLine(b.readUtf(), b.readUtf()));
            return new S2C_GuildInfoData(open, in, name, color, desc, status, mc, mx, yr, mem);
        }

        static void handle(S2C_GuildInfoData m, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> ClientBridge.onGuildInfoData(m));
            ctx.get().setPacketHandled(true);
        }
    }

    // ===== Client bridge hooks (implemented in ClientScreens.java) =====
    public static class ClientBridge {
        public static void onGuildListData(S2C_GuildListData data) { /* set by client file */ }
        public static void onGuildInfoData(S2C_GuildInfoData data) { /* set by client file */ }
    }
}
