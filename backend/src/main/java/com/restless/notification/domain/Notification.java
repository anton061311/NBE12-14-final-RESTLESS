package com.restless.notification.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "notifications")
public class Notification {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "notification_id")
    private Long id;

    private Long userId;
    private String type;
    private String title;
    private String body;
    private String targetType;
    private Long targetId;
    private String eventKey;
    private String collapseKey;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant occurredAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant readAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant updatedAt;

    protected Notification() {}

    public Long getId() { return id; }
    public String getType() { return type; }
    public String getTitle() { return title; }
    public String getBody() { return body; }
    public String getTargetType() { return targetType; }
    public Long getTargetId() { return targetId; }
    public Instant getOccurredAt() { return occurredAt; }
    public Instant getReadAt() { return readAt; }
}
