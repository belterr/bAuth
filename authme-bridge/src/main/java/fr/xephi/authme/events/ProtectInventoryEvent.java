package fr.xephi.authme.events;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;

/** Never fired by the bridge. */
public class ProtectInventoryEvent extends CustomEvent implements Cancellable {

    private final Player player;

    public ProtectInventoryEvent(Player player, boolean isAsync) {
        super(isAsync);
        this.player = player;
    }

    public Player getPlayer() {
        return player;
    }

    private boolean cancelled;

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    /** Always empty: bAuth keeps inventories itself. */
    public ItemStack[] getStoredInventory() {
        return new ItemStack[0];
    }

    /** Always empty: bAuth keeps inventories itself. */
    public ItemStack[] getStoredArmor() {
        return new ItemStack[0];
    }

    private static final HandlerList HANDLERS = new HandlerList();

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }
}
