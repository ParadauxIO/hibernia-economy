package io.paradaux.treasuryrestapi.mapper;

import java.math.BigDecimal;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OversightMapper {
    @Update("""
            UPDATE direct_debit_mandate SET status=#{next},
              ended_at=IF(#{next}='CANCELLED',UTC_TIMESTAMP(),NULL),
              ended_by_uuid_bin=IF(#{next}='CANCELLED',UUID_TO_BIN(#{actor}),NULL),
              end_reason=IF(#{next}='CANCELLED','Cancelled by administrator',NULL),
              next_due_at=IF(#{next}='CANCELLED',NULL,next_due_at)
            WHERE mandate_id=#{id} AND status=#{expected}
            """)
    int transition(
            @Param("id") long id,
            @Param("expected") String expected,
            @Param("next") String next,
            @Param("actor") String actor);

    @Insert("""
            INSERT INTO direct_debit_intervention
                (mandate_id,actor_uuid_bin,previous_status,new_status,reason,changed_at)
            VALUES (#{id},UUID_TO_BIN(#{actor}),#{expected},#{next},#{reason},UTC_TIMESTAMP(3))
            """)
    void logChange(
            @Param("id") long id,
            @Param("expected") String expected,
            @Param("next") String next,
            @Param("actor") String actor,
            @Param("reason") String reason);

    @Update("""
            UPDATE government_key_policy SET payment_limit=#{payment}, daily_limit=#{daily}, revision=revision+1
             WHERE key_id=#{id} AND revision=#{revision}
            """)
    int limits(
            @Param("id") long id,
            @Param("revision") int revision,
            @Param("payment") BigDecimal payment,
            @Param("daily") BigDecimal daily);

    @Insert("""
            INSERT INTO government_key_limit_change
                (key_id,revision,actor_uuid_bin,payment_limit,daily_limit,reason,changed_at)
            SELECT key_id,revision,UUID_TO_BIN(#{actor}),payment_limit,daily_limit,#{reason},UTC_TIMESTAMP(3)
              FROM government_key_policy WHERE key_id=#{id}
            """)
    void logLimits(@Param("id") long id, @Param("actor") String actor, @Param("reason") String reason);
}
