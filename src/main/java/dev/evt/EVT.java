package dev.evt;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.InputConstants;

import dev.evt.gui.ChatHint;
import dev.evt.gui.EvtScreen;
import dev.evt.module.EvokerTrig;
import dev.evt.module.Module;
import dev.evt.module.Owner;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.world.InteractionResult;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/**
 * E.V.T entrypoint. There are no managers here — this class owns the module
 * list, drives the few Fabric callbacks the modules need, and polls keybinds.
 */
public final class EVT implements ClientModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("evt");

    public static final Owner OWNER = new Owner();
    public static final EvokerTrig EVOKER_TRIG = new EvokerTrig();
    public static final List<Module> MODULES = List.of(OWNER, EVOKER_TRIG);

    /** Own "EVT" section in Options > Controls > Key Binds. */
    private static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("evt", "evt"));

    private static KeyMapping openGui;
    private static KeyMapping commandPrefix;
    private boolean openRequested;
    private final Set<Integer> downKeys = new HashSet<>();

    /** True when the event matches the (rebindable) GUI-open key. */
    public static boolean matchesOpenKey(net.minecraft.client.input.KeyEvent event) {
        return openGui != null && openGui.matches(event);
    }

    /**
     * The chat command prefix — the printable character of the "Command
     * Prefix" keybind (default {@code .}), so it can be changed in
     * Options > Controls > Key Binds > EVT. Falls back to "." when the bound
     * key has no printable character.
     */
    public static String commandPrefix() {
        if (commandPrefix != null) {
            InputConstants.Key key = KeyMappingHelper.getBoundKeyOf(commandPrefix);
            if (key != null && key.getType() == InputConstants.Type.KEYSYM) {
                String name = GLFW.glfwGetKeyName(key.getValue(), 0);
                if (name != null && !name.isBlank()) return name;
            }
        }
        return ".";
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        openGui = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.evt.open_gui", GLFW.GLFW_KEY_RIGHT_SHIFT, KEY_CATEGORY));
        commandPrefix = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.evt.command_prefix", GLFW.GLFW_KEY_PERIOD, KEY_CATEGORY));

        // "<prefix>..." chat commands are intercepted instead of being sent.
        // (The GUI open is deferred a tick — the chat screen is still closing.)
        ClientSendMessageEvents.ALLOW_CHAT.register(message -> {
            String trimmed = message.trim();
            String prefix = commandPrefix();
            if (!trimmed.startsWith(prefix)) return true;
            String body = trimmed.substring(prefix.length()).trim();

            if (body.equalsIgnoreCase("evt")) {
                openRequested = true;
                return false;
            }

            String[] parts = body.split("\\s+");
            if (parts.length == 4
                    && parts[0].equalsIgnoreCase("set")
                    && parts[1].equalsIgnoreCase("nearest")
                    && parts[2].equalsIgnoreCase("windcharge")) {
                OWNER.setNearestWindCharge(parts[3]);
                return false;
            }
            return true; // not one of ours — let it send
        });

        ChatHint.register();

        // Self-action packets: these callbacks fire exactly when the local
        // player initiates an interaction (i.e. the packet goes out), which is
        // the only trustworthy signal that WE own a spawned entity.
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClientSide()) OWNER.onSelfUseItem(player, hand);
            return InteractionResult.PASS;
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClientSide()) OWNER.onSelfUseBlock(player, world, hand, hit);
            return InteractionResult.PASS;
        });
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world.isClientSide()) OWNER.onSelfAttack(player, entity);
            return InteractionResult.PASS;
        });


        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("evt", "tags"), (graphics, tickCounter) -> {
            float partialTick = tickCounter.getGameTimeDeltaPartialTick(true);
            for (Module m : MODULES) {
                if (m.isEnabled()) m.onHud(graphics, partialTick);
            }
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (overlay) return;
            String text = message.getString();
            for (Module m : MODULES) {
                if (m.isEnabled()) m.onChat(text);
            }
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            for (Module m : MODULES) m.onDisconnect();
            Config.save();
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> Config.save());
    }

    private void onTick(Minecraft mc) {
        // Drain clicks even when they can't open the GUI, so presses made while a
        // container/chat was open don't fire later. Only opens with no other
        // screen up and the game window focused.
        while (openGui.consumeClick()) {
            if (mc.gui.screen() == null && mc.getWindow().isFocused()) {
                mc.gui.setScreen(new EvtScreen());
            }
        }

        if (openRequested && mc.gui.screen() == null) {
            openRequested = false;
            mc.gui.setScreen(new EvtScreen());
        }

        if (mc.gui.screen() == null && mc.getWindow().isFocused()) pollBinds(mc);

        for (Module m : MODULES) {
            if (m.isEnabled()) m.onTick();
        }
        Config.tick();
    }

    /** Edge-detected GLFW polling for the per-module toggle binds (keys + mouse buttons). */
    private void pollBinds(Minecraft mc) {
        for (Module m : MODULES) {
            if (!m.bind.bound()) continue;
            int code = m.bind.get();
            boolean down = m.bind.isMouse()
                    ? GLFW.glfwGetMouseButton(mc.getWindow().handle(), m.bind.mouseButton()) == GLFW.GLFW_PRESS
                    : InputConstants.isKeyDown(mc.getWindow(), code);
            if (down && downKeys.add(code)) m.toggle();
            if (!down) downKeys.remove(code);
        }
    }
}
