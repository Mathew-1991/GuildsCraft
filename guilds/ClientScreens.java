package com.guilds;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ScrollPanel;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Mod.EventBusSubscriber(modid = GuildsMod.MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public class ClientScreens {
    static {
        // wire client callbacks into server file bridge (keeps file count at 2)
        GuildsMod.ClientBridge.onGuildListData = ClientScreens::onGuildListData;
        GuildsMod.ClientBridge.onGuildInfoData = ClientScreens::onGuildInfoData;
    }

    // Store last payloads so screens can refresh
    private static GuildsMod.S2C_GuildListData lastList = new GuildsMod.S2C_GuildListData(List.of(), false);
    private static GuildsMod.S2C_GuildInfoData lastInfo = GuildsMod.S2C_GuildInfoData.emptyOpen();

    public static void onGuildListData(GuildsMod.S2C_GuildListData data) {
        lastList = data;

        if (data.openScreen) {
            Minecraft.getInstance().setScreen(new GuildListScreen());
            // request actual data after opening
            GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildList());
        } else {
            Screen s = Minecraft.getInstance().screen;
            if (s instanceof GuildListScreen gls) gls.apply(data);
        }
    }

    public static void onGuildInfoData(GuildsMod.S2C_GuildInfoData data) {
        lastInfo = data;

        if (data.openScreen) {
            Minecraft.getInstance().setScreen(new GuildInfoScreen());
            GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildInfo());
        } else {
            Screen s = Minecraft.getInstance().screen;
            if (s instanceof GuildInfoScreen gis) gis.apply(data);
        }
    }

    // ===== Guild List Screen (shows description) =====
    public static class GuildListScreen extends Screen {
        private List<GuildsMod.S2C_GuildListData.Entry> entries = new ArrayList<>();
        private GuildScroll scroll;

        protected GuildListScreen() {
            super(Component.literal("Guild List"));
        }

        @Override
        protected void init() {
            apply(lastList);

            int w = this.width;
            int h = this.height;

            this.addRenderableWidget(Button.builder(Component.literal("Refresh"), btn -> {
                GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildList());
            }).bounds(w - 90, 10, 80, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("My Guild"), btn -> {
                Minecraft.getInstance().setScreen(new GuildInfoScreen());
                GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildInfo());
            }).bounds(10, 10, 80, 20).build());

            scroll = new GuildScroll(Minecraft.getInstance(), w - 20, h - 50, 40, h - 10);
            this.addRenderableWidget(scroll);
        }

        void apply(GuildsMod.S2C_GuildListData data) {
            this.entries = new ArrayList<>(data.entries);
            if (scroll != null) scroll.setEntries(entries);
        }

        @Override
        public void render(GuiGraphics gg, int mx, int my, float partial) {
            this.renderBackground(gg);
            gg.drawCenteredString(this.font, this.title, this.width / 2, 14, 0xFFFFFF);
            super.render(gg, mx, my, partial);
        }

        class GuildScroll extends ScrollPanel {
            private List<GuildsMod.S2C_GuildListData.Entry> list = List.of();

            GuildScroll(Minecraft mc, int width, int height, int top, int bottom) {
                super(mc, width, height, top, bottom);
            }

            void setEntries(List<GuildsMod.S2C_GuildListData.Entry> e) {
                this.list = e;
                this.setScrollAmount(0);
            }

            @Override
            protected int getContentHeight() {
                return list.size() * 48;
            }

            @Override
            protected void drawPanel(GuiGraphics gg, int entryRight, int relativeY, int mx, int my) {
                int x = this.left + 6;
                int y = this.top + 6 - (int) this.scrollDistance;

                for (int i = 0; i < list.size(); i++) {
                    var e = list.get(i);

                    int cardY = y + i * 48;
                    if (cardY + 44 < this.top || cardY > this.bottom) continue;

                    ChatFormatting fmt = ChatFormatting.getByName(e.colorName);
                    if (fmt == null) fmt = ChatFormatting.WHITE;

                    String line1 = e.name + "  [" + e.status + "]  (" + e.memberCount + "/" + e.maxMembers + ")";
                    String line2 = "Owner: " + e.ownerName;
                    String line3 = e.desc == null ? "" : e.desc;

                    gg.drawString(font, Component.literal(line1).withStyle(fmt), x, cardY, 0xFFFFFF);
                    gg.drawString(font, line2, x, cardY + 12, 0xBBBBBB);
                    gg.drawString(font, line3, x, cardY + 24, 0xAAAAAA);

                    // Join button area (clickable text)
                    if (e.joinable) {
                        gg.drawString(font, Component.literal("[JOIN]").withStyle(ChatFormatting.GREEN), entryRight - 70, cardY + 12, 0xFFFFFF);
                        // click handling via mouseClicked override
                    } else {
                        gg.drawString(font, Component.literal("[JOIN]").withStyle(ChatFormatting.DARK_GRAY), entryRight - 70, cardY + 12, 0xFFFFFF);
                    }
                }
            }

            @Override
            public boolean mouseClicked(double mx, double my, int button) {
                if (button != 0) return super.mouseClicked(mx, my, button);

                int entryRight = this.left + this.width - 6;
                int xJoin = entryRight - 70;
                int y = this.top + 6 - (int) this.scrollDistance;

                for (int i = 0; i < list.size(); i++) {
                    var e = list.get(i);
                    int cardY = y + i * 48;
                    if (cardY + 44 < this.top || cardY > this.bottom) continue;

                    // join click box around [JOIN]
                    if (mx >= xJoin && mx <= xJoin + 45 && my >= cardY + 12 && my <= cardY + 22) {
                        if (e.joinable) {
                            GuildsMod.NET.sendToServer(new GuildsMod.C2S_JoinOpenGuild(e.id));
                            GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildList());
                        }
                        return true;
                    }
                }

                return super.mouseClicked(mx, my, button);
            }
        }
    }

    // ===== Guild Info Screen =====
    public static class GuildInfoScreen extends Screen {
        private GuildsMod.S2C_GuildInfoData data = lastInfo;

        protected GuildInfoScreen() {
            super(Component.literal("Guild Info"));
        }

        @Override
        protected void init() {
            apply(lastInfo);

            int w = this.width;
            this.addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> {
                GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildInfo());
            }).bounds(w - 90, 10, 80, 20).build());

            this.addRenderableWidget(Button.builder(Component.literal("Guild List"), b -> {
                Minecraft.getInstance().setScreen(new GuildListScreen());
                GuildsMod.NET.sendToServer(new GuildsMod.C2S_RequestGuildList());
            }).bounds(10, 10, 90, 20).build());
        }

        void apply(GuildsMod.S2C_GuildInfoData d) {
            this.data = d;
        }

        @Override
        public void render(GuiGraphics gg, int mx, int my, float partial) {
            this.renderBackground(gg);

            if (!data.inGuild) {
                gg.drawCenteredString(this.font, Component.literal("You are not in a guild."), this.width / 2, 60, 0xFFFFFF);
                gg.drawCenteredString(this.font, Component.literal("Use /guild list or /guild create <name>"), this.width / 2, 74, 0xBBBBBB);
                super.render(gg, mx, my, partial);
                return;
            }

            ChatFormatting fmt = ChatFormatting.getByName(data.colorName);
            if (fmt == null) fmt = ChatFormatting.WHITE;

            gg.drawCenteredString(this.font, Component.literal(data.name).withStyle(fmt), this.width / 2, 16, 0xFFFFFF);
            gg.drawCenteredString(this.font, Component.literal(data.status + "  (" + data.memberCount + "/" + data.maxMembers + ")  Rank: " + data.yourRank),
                    this.width / 2, 30, 0xBBBBBB);

            gg.drawString(this.font, "Description:", 20, 50, 0xFFFFFF);
            gg.drawString(this.font, data.desc == null ? "" : data.desc, 20, 62, 0xAAAAAA);

            gg.drawString(this.font, "Members:", 20, 86, 0xFFFFFF);

            int y = 100;
            for (int i = 0; i < Math.min(18, data.members.size()); i++) {
                var m = data.members.get(i);
                gg.drawString(this.font, m.name + " - " + m.rank, 20, y + i * 10, 0xDDDDDD);
            }

            // Rank-gated buttons: add later (promote/demote/invite/status) once you confirm exact permissions.
            super.render(gg, mx, my, partial);
        }
    }

    // Hack to keep file count at 2: overwrite bridge methods at runtime
    private interface BridgeSetter {
        void set(java.util.function.Consumer<GuildsMod.S2C_GuildListData> list, java.util.function.Consumer<GuildsMod.S2C_GuildInfoData> info);
    }

    static {
        try {
            // Replace no-op methods in GuildsMod.ClientBridge via reflection-safe assignment pattern
            // (If your IDE complains, you can instead directly implement static methods in GuildsMod.ClientBridge.)
            GuildsMod.ClientBridge.onGuildListData = ClientScreens::onGuildListData;
            GuildsMod.ClientBridge.onGuildInfoData = ClientScreens::onGuildInfoData;
        } catch (Throwable ignored) {}
    }
}
