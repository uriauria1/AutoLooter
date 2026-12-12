package autolooter;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

/**
 * Client entrypoint: wires AutoLooter into Fabric.
 *   ]  toggle the looter        [  open the settings GUI      (both rebindable in Controls > Miscellaneous)
 * Commands: /looter seed|scan|scanall|list|go|stop|radius|mode|reset  (see ShipScout)
 */
public class AutoLooterMod implements ClientModInitializer {
    public static AutoLooter looter;

    @Override
    public void onInitializeClient() {
        looter = new AutoLooter();
        looter.loadConfig();

        KeyBinding toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autolooter.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_BRACKET, KeyBinding.Category.MISC));
        KeyBinding guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autolooter.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_BRACKET, KeyBinding.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggleKey.wasPressed()) looter.toggle();
            while (guiKey.wasPressed()) looter.openGui();
            looter.tick();
            ShipScout.tick(client);
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> ShipScout.register(dispatcher));
        HudRenderCallback.EVENT.register((ctx, tickCounter) -> { looter.renderHud(ctx); ShipScout.renderHud(ctx); });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> looter.saveConfig());
    }
}
