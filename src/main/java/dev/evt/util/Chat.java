package dev.evt.util;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** Client-side chat output with legacy {@code &}-style color codes. */
public final class Chat {

    private Chat() {}

    /** Sends a client-only chat line; {@code &} codes are translated to {@code §}. */
    public static void send(String message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        mc.gui.hud.getChat().addClientSystemMessage(Component.literal(colorize(message)));
    }

    public static String colorize(String message) {
        char[] chars = message.toCharArray();
        for (int i = 0; i < chars.length - 1; i++) {
            if (chars[i] == '&' && "0123456789abcdefklmnor".indexOf(Character.toLowerCase(chars[i + 1])) >= 0) {
                chars[i] = '§';
            }
        }
        return new String(chars);
    }
}
