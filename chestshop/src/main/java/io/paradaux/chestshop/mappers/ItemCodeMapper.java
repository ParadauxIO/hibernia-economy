package io.paradaux.chestshop.mappers;

import io.paradaux.chestshop.model.Item;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * MyBatis mapper for the {@code items} table ({@code items.db}) — the auto-increment id
 * ↔ serialized-item-blob store a shop references by a short code on its sign. Annotation
 * SQL in the SQLite dialect (PAR-282).
 */
@Mapper
public interface ItemCodeMapper {

    // ---- Schema (idempotent; run at startup by DatabaseModule) ------------------

    /** Create the items table if absent. Required — a failure aborts startup. */
    @Update("""
            CREATE TABLE IF NOT EXISTS items (
                id   INTEGER PRIMARY KEY AUTOINCREMENT,
                code VARCHAR NOT NULL
            )
            """)
    void createTable();

    /** Index on the blob column for the code lookup. Required. */
    @Update("CREATE INDEX IF NOT EXISTS idx_items_code ON items(code)")
    void createCodeIndex();

    // ---- Queries ---------------------------------------------------------------

    /**
     * The id of the row whose blob equals {@code blob}, or {@code null}. Several rows can hold the same
     * item (PAR-674); the oldest one is the item's code, so that all of them lead to one.
     */
    @Select("SELECT id FROM items WHERE code = #{blob} ORDER BY id LIMIT 1")
    Integer findIdByBlob(@Param("blob") String blob);

    /** Inserts a new blob; the generated id is set back onto {@code item}. */
    @Insert("INSERT INTO items(code) VALUES(#{base64ItemCode})")
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    void insert(Item item);

    /** The blob stored under {@code id}, or {@code null}. */
    @Select("SELECT code FROM items WHERE id = #{id}")
    String findBlobById(@Param("id") int id);

    /** Replaces the blob stored under {@code id} (used by the blob encoding migration). */
    @Update("UPDATE items SET code = #{blob} WHERE id = #{id}")
    void updateBlob(@Param("id") int id, @Param("blob") String blob);

    /** Replaces the blobs of many existing rows in one commit, which is far faster than one commit each. */
    @Insert("""
            <script>
            INSERT INTO items(id, code) VALUES
            <foreach collection="rows" item="row" separator=",">(#{row.id}, #{row.base64ItemCode})</foreach>
            ON CONFLICT(id) DO UPDATE SET code = excluded.code
            </script>
            """)
    void updateBlobs(@Param("rows") List<Item> rows);

    /** Every stored id, ascending — the metadata migration fetches/updates each blob by id. */
    @Select("SELECT id FROM items ORDER BY id")
    List<Integer> findAllIds();

    /** Total stored items. */
    @Select("SELECT COUNT(*) FROM items")
    long count();
}
