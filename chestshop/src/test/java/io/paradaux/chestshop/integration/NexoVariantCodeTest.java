package io.paradaux.chestshop.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.impl.ItemCodeServiceImpl;
import io.paradaux.chestshop.services.impl.MaterialServiceImpl;
import io.paradaux.chestshop.support.InMemoryItemCodeMapper;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Map;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A variant of a custom item (the base item with extra data, here a dye) is named
 * {@code <id>#<code>}. Naming it reads the item store; only the registering call stores a code
 * (ADT-241).
 *
 * <p>The Nexo API is not on the test classpath. The adaptor looks a base item up in its own cache
 * before it asks Nexo, so the test places the base item there and wires the item store directly.
 */
class NexoVariantCodeTest extends ServerTest {

    private static final String ID = "test_helmet";

    @TempDir
    Path dataDir;

    private InMemoryItemCodeMapper store;
    private ItemCodeServiceImpl codes;
    private NexoIntegration nexo;
    private Field wiredCodes;
    private Object codesBefore;
    private Map<String, ItemStack> baseItems;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void wire() throws Exception {
        store = new InMemoryItemCodeMapper();
        codes = new ItemCodeServiceImpl(store, new MaterialServiceImpl(TestConfigs.defaults()), dataDir.toFile());
        nexo = new NexoIntegration(mock(ItemService.class), codes);

        Class<?> state = Class.forName(NexoIntegration.class.getName() + "$Nexo");
        wiredCodes = state.getDeclaredField("itemCodes");
        wiredCodes.setAccessible(true);
        codesBefore = wiredCodes.get(null);
        wiredCodes.set(null, codes);
        Field cache = state.getDeclaredField("baseItemCache");
        cache.setAccessible(true);
        baseItems = (Map<String, ItemStack>) cache.get(null);
        baseItems.put(ID, base());
    }

    @AfterEach
    void unwire() throws Exception {
        baseItems.remove(ID);
        wiredCodes.set(null, codesBefore);
    }

    private static ItemStack base() {
        ItemStack helmet = new ItemStack(Material.LEATHER_HELMET);
        helmet.editMeta(meta -> meta.getPersistentDataContainer()
                .set(NamespacedKey.fromString("nexo:id"), PersistentDataType.STRING, ID));
        return helmet;
    }

    private static ItemStack variant() {
        ItemStack helmet = base();
        helmet.editMeta(LeatherArmorMeta.class, meta -> meta.setColor(Color.RED));
        return helmet;
    }

    @Test
    void namingAVariantWithoutACode_storesNothing_andGivesNoName() {
        assertThat(nexo.queryString(variant(), 0)).isNull();
        assertThat(store.inserts()).isZero();
    }

    @Test
    void registeringAVariant_storesItsCodeOnce_andNamingItThenGivesTheSameName() {
        String name = nexo.registerString(variant(), 0);

        assertThat(store.inserts()).isEqualTo(1);
        assertThat(name).isEqualTo(ID + "#" + codes.findItemCode(variant()));
        assertThat(nexo.queryString(variant(), 0)).isEqualTo(name);
        assertThat(nexo.registerString(variant(), 0)).isEqualTo(name);
        assertThat(store.inserts()).isEqualTo(1);
    }

    @Test
    void theBaseItem_isNamedByItsId_andIsNeverStored() {
        assertThat(nexo.queryString(base(), 0)).isEqualTo(ID);
        assertThat(nexo.registerString(base(), 0)).isEqualTo(ID);
        assertThat(store.inserts()).isZero();
    }
}
