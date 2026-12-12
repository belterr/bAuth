package fr.xephi.authme;

import dev.belterr.bauth.authmebridge.EventRelay;
import dev.belterr.bauth.paper.compat.AuthMeBackend;
import fr.xephi.authme.api.v3.AuthMeApiAccess;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The bridge plugin. Its class has AuthMe's name because plugins written for AuthMe cast
 * {@code getPlugin("AuthMe")} to it; it is not AuthMe.
 */
public class AuthMe extends JavaPlugin {

    /** The AuthMe API version this bridge reproduces. */
    private static final String API_VERSION = "6.0.1";

    public AuthMe() {
    }

    public static String getPluginName() {
        return "AuthMe";
    }

    /** The AuthMe version whose API this bridge offers, for plugins that check it. */
    public static String getPluginVersion() {
        return API_VERSION;
    }

    public static String getPluginBuildNumber() {
        return "bAuth";
    }

    @Override
    public void onEnable() {
        for (Plugin other : getServer().getPluginManager().getPlugins()) {
            if (other.getName().equals("AuthMe")) {
                getSLF4JLogger().error("AuthMe is installed too: remove it or remove {}. They cannot run together.",
                        getName());
                stopOrUnload();
                return;
            }
        }
        AuthMeBackend backend = getServer().getServicesManager().load(AuthMeBackend.class);
        String version = getPluginMeta().getVersion();
        if (backend == null) {
            getSLF4JLogger().error("bAuth is not running: the AuthMe API is not available");
            stopOrUnload();
            return;
        }
        if (!backend.version().equals(version)) {
            getSLF4JLogger().error("This bridge is for bAuth {}, but bAuth {} is installed: use the bridge "
                    + "that came with it", version, backend.version());
            stopOrUnload();
            return;
        }
        AuthMeApiAccess.install(this, backend);
        getServer().getPluginManager().registerEvents(new EventRelay(getServer()), this);
        getSLF4JLogger().info("AuthMe API {} available to other plugins, answered by bAuth {}", API_VERSION, version);
    }

    public void stopOrUnload() {
        getServer().getPluginManager().disablePlugin(this);
    }

    @Override
    public void onDisable() {
        AuthMeApiAccess.uninstall();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String commandLabel, String[] args) {
        return false;
    }
}
