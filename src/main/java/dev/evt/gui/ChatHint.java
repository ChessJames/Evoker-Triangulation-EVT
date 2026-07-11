package dev.evt.gui;

import java.util.ArrayList;
import java.util.List;

import org.lwjgl.glfw.GLFW;

import dev.evt.EVT;
import dev.evt.mixin.ChatScreenAccessor;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;

/**
 * The vanilla-style command hint for the E.V.T chat commands: typing the
 * command prefix in chat pops a suggestion box above the input bar (like
 * {@code /} commands get), and Tab completes the highlighted suggestion.
 */
public final class ChatHint {

    /** Matches the vanilla command-suggestion backdrop. */
    private static final int BG = 0xD0000000;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int TYPED = 0xFFFFFF00;
    private static final int DESC = 0xFFAAAAAA;

    /** Completable command bodies (no prefix) and their argument hints. */
    private record Cmd(String literal, String args) {}

    private static final List<Cmd> COMMANDS = List.of(
            new Cmd("evt", ""),
            new Cmd("set nearest windcharge ", "<player>"));

    private ChatHint() {}

    public static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (!(screen instanceof ChatScreen chat)) return;
            ScreenEvents.afterExtract(screen).register((s, graphics, mouseX, mouseY, tickDelta) ->
                    render(chat, graphics));
            ScreenKeyboardEvents.allowKeyPress(screen).register((s, keyEvent) -> {
                if (keyEvent.key() == GLFW.GLFW_KEY_TAB) {
                    List<Cmd> matched = matches(chat);
                    if (!matched.isEmpty()) {
                        String full = EVT.commandPrefix() + matched.get(0).literal();
                        if (input(chat).getValue().length() < full.length()) {
                            input(chat).setValue(full);
                        }
                        return false;
                    }
                }
                return true;
            });
        });
    }

    private static EditBox input(ChatScreen chat) {
        return ((ChatScreenAccessor) chat).evt$input();
    }

    /** Commands the current input is a (partial or full) match of. */
    private static List<Cmd> matches(ChatScreen chat) {
        String text = input(chat).getValue();
        String prefix = EVT.commandPrefix();
        List<Cmd> result = new ArrayList<>();
        if (text.isEmpty() || !text.startsWith(prefix)) return result;
        String body = text.substring(prefix.length());
        for (Cmd cmd : COMMANDS) {
            boolean partial = body.length() <= cmd.literal().length()
                    && cmd.literal().regionMatches(true, 0, body, 0, body.length());
            // Full match plus argument text still counts for the set command.
            boolean withArgs = !cmd.args().isEmpty()
                    && body.length() > cmd.literal().length()
                    && body.regionMatches(true, 0, cmd.literal(), 0, cmd.literal().length());
            if (partial || withArgs) result.add(cmd);
        }
        return result;
    }

    private static void render(ChatScreen chat, GuiGraphicsExtractor graphics) {
        List<Cmd> matched = matches(chat);
        if (matched.isEmpty()) return;
        Font font = Minecraft.getInstance().font;

        String prefix = EVT.commandPrefix();
        String typed = input(chat).getValue();
        int x = 2;
        int rowH = 12;
        int bottom = chat.height - 14;             // just above the chat input bar

        for (int i = 0; i < matched.size(); i++) {
            Cmd cmd = matched.get(i);
            String full = prefix + cmd.literal();
            String rest = typed.length() < full.length() ? full.substring(typed.length()) : "";
            boolean complete = rest.isEmpty();
            String argHint = cmd.args().isEmpty() ? "" : cmd.args() + " ";
            String action = i == 0 ? (complete ? " press Enter" : " press Tab") : "";

            int width = 4 + font.width(typed) + font.width(rest) + font.width(argHint) + font.width(action) + 4;
            int top = bottom - rowH * (i + 1);

            graphics.fill(x, top, x + width, top + rowH, BG);
            int textY = top + 2;
            int cx = x + 4;
            graphics.text(font, typed, cx, textY, TYPED, false);
            cx += font.width(typed);
            graphics.text(font, rest, cx, textY, TEXT, false);
            cx += font.width(rest);
            graphics.text(font, argHint, cx, textY, DESC, false);
            cx += font.width(argHint);
            graphics.text(font, action, cx, textY, DESC, false);
        }
    }
}
