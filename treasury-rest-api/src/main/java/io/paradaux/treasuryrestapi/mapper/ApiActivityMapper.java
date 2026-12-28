package io.paradaux.treasuryrestapi.mapper;

import java.time.LocalDateTime;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** The only SQL touching {@code api_activity} and {@code api_address_usage} on the write side. */
@Mapper
public interface ApiActivityMapper {

    @Insert("""
            INSERT INTO api_activity (at, key_id, app_id, credential_id, grant_id, authority_uuid_bin,
                                      method, route, outcome, txn_id, source_ip, user_agent)
            VALUES (UTC_TIMESTAMP(3), #{keyId}, #{appId}, #{credentialId}, #{grantId}, #{authority},
                    #{method}, #{route}, #{outcome}, #{txnId}, #{sourceIp}, #{userAgent})
            """)
    void insertActivity(
            @Param("keyId") Long keyId,
            @Param("appId") Long appId,
            @Param("credentialId") Long credentialId,
            @Param("grantId") Long grantId,
            @Param("authority") UUID authority,
            @Param("method") String method,
            @Param("route") String route,
            @Param("outcome") int outcome,
            @Param("txnId") Long txnId,
            @Param("sourceIp") String sourceIp,
            @Param("userAgent") String userAgent);

    /** Adds to the running total, so several replicas can flush the same row. */
    @Insert("""
            INSERT INTO api_address_usage (subject_type, subject_id, source_ip, first_seen, last_seen, requests)
            VALUES (#{subjectType}, #{subjectId}, #{sourceIp}, #{firstSeen}, #{lastSeen}, #{requests})
            ON DUPLICATE KEY UPDATE
                first_seen = LEAST(first_seen, VALUES(first_seen)),
                last_seen = GREATEST(last_seen, VALUES(last_seen)),
                requests = requests + VALUES(requests)
            """)
    void addAddressUsage(
            @Param("subjectType") String subjectType,
            @Param("subjectId") long subjectId,
            @Param("sourceIp") String sourceIp,
            @Param("firstSeen") LocalDateTime firstSeen,
            @Param("lastSeen") LocalDateTime lastSeen,
            @Param("requests") long requests);
}
