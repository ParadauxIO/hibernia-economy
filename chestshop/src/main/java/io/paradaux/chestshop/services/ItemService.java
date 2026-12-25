package io.paradaux.chestshop.services;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/**
 * Resolves the item/sign strings ChestShop puts on signs. Replaces the
 * {@code ItemParseEvent} / {@code ItemStringQueryEvent} / {@code MaterialParseEvent} /
 * {@code SignValidationEvent} carriers and their resolver "listeners" with direct,
 * ordered service methods (PAR-282). The resolution order is:
 * <ul>
 *   <li>{@link #parse}: custom-item resolver (if registered) → configured alias
 *       → potion/enchanted-book shorthand → vanilla material (the alias step overrides a custom-item match,
 *       as before);</li>
 *   <li>{@link #queryString}: custom-item key (if registered) → configured vanilla-code alias
 *       → potion/enchanted-book shorthand (sign-width requests only) → vanilla name,
 *       followed by the legacy event and alias override;</li>
 *   <li>{@link #parseMaterial}: a single resolver.</li>
 * </ul>
 *
 * <p>Sign-format validation is pure and lives on {@code SignService.validateSign}.</p>
 *
 * <p>The optional custom-item integration (a softdepend such as Nexo) registers a
 * {@link CustomItemResolver} when it hooks — the service never references the integration's
 * classes directly, keeping them off the call path when the plugin is absent (PAR-314).
 */
public interface ItemService {

    /** Register a custom-item resolver (a soft-dependency integration hooks itself in here). */
    void registerCustomItemResolver(CustomItemResolver resolver);

    /** Reload the configurable item aliases (and Nexo's nexo.yml, if hooked) from disk (on {@code /chestshop reload}). */
    void reloadAliases();

    /** Parse a sign item string into an {@link ItemStack} (Nexo / alias / vanilla material), or {@code null}. */
    ItemStack parse(String itemString);

    /** The sign string for an item (Nexo / vanilla name / configured alias), within {@code maxWidth}. */
    String queryString(ItemStack item, int maxWidth);

    /** Resolve the material part of an item code (vanilla material lookup), or {@code null}. */
    Material parseMaterial(String materialString, short data);

    /** A comma-joined "count name" list for a set of stacks (used in trade/give messages). */
    String getItemList(ItemStack[] items);

    /** Stable provider ID, or null for ordinary items. */
    default String customItemId(ItemStack item) {
        return null;
    }

    /** Stable custom ID, or the full item code for ordinary items. */
    default String wildcardName(ItemStack item) {
        return getName(item);
    }

    /** The item's full (untruncated) ChestShop name/code. */
    String getName(ItemStack itemStack);

    /**
     * The item's ChestShop name/code, constrained to {@code maxWidth} pixels (0 = unlimited).
     * Throws {@link IllegalArgumentException} if a width-shortened code no longer round-trips
     * back to the same item.
     */
    String getName(ItemStack itemStack, int maxWidth);

    /**
     * The item's name as it appears on a sign (constrained to the sign width). Read-only: an item with
     * custom data that has no stored code yet is named by its custom id or material instead.
     */
    String getSignName(ItemStack itemStack);

    /**
     * As {@link #getSignName}, but stores the item's code first if it has none. Only for writing an item
     * onto a sign: creating a shop, or filling in a sign whose item line is {@code ?}.
     */
    String registerSignName(ItemStack itemStack);

    /**
     * As {@link #getName(ItemStack, int)}, but stores the item's code first if it has none. Only for the
     * places that need the exact item's own name: {@code /iteminfo} and the key of a recorded sale.
     */
    String registerName(ItemStack itemStack, int maxWidth);

    /** Why a new item code may not be stored. */
    enum RegistrationRefusal {
        /** The item's code is above the configured size cap. */
        TOO_LARGE("chestshop.ITEM_TOO_LARGE"),
        /** The player has stored their share of new codes for the minute. */
        LIMIT_REACHED("chestshop.ITEM_REGISTRATION_LIMIT");

        private final String messageKey;

        RegistrationRefusal(String messageKey) {
            this.messageKey = messageKey;
        }

        public String messageKey() {
            return messageKey;
        }
    }

    /**
     * Whether {@code player} could store a code for {@code item} now: empty when it can, or when the item
     * needs no new row. Stores and uses nothing. A {@code null} player (the console) has no budget.
     */
    default java.util.Optional<RegistrationRefusal> checkRegistration(java.util.UUID player, ItemStack itemStack) {
        return java.util.Optional.empty();
    }

    /**
     * As {@link #checkRegistration}, but uses one unit of the player's budget when the item needs a new
     * row. Call it immediately before {@link #registerName} or {@link #registerSignName}, which stay
     * unbudgeted for sales and integrations.
     */
    default java.util.Optional<RegistrationRefusal> claimRegistration(java.util.UUID player, ItemStack itemStack) {
        return java.util.Optional.empty();
    }

    /** Appended to the key of an item with no stored code; no stored code is ever empty. */
    String UNREGISTERED_KEY_MARKER = "#";

    /**
     * Whether {@link #registerName} would store a new row for this item. Read-only; false for an item whose
     * name is already exact.
     */
    default boolean needsCodeStored(ItemStack itemStack) {
        return false;
    }

    /**
     * Whether {@link #getName} can only offer a fallback for this item (no stored code), a name that
     * other items share and so must not be used as a key.
     */
    default boolean hasFallbackName(ItemStack itemStack) {
        return false;
    }

    /**
     * The name to show players in chat, dialogs and the registry: the potion/enchanted-book
     * shorthand when the item's sign shows one, otherwise the full name/code. Never use it as an
     * identity: stored keys, wildcard matching and permissions keep {@link #getName(ItemStack)}.
     */
    String getDisplayName(ItemStack itemStack);
}
