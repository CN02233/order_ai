package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.util.StreamUtils;

/**
 * EN: V9 migration tests against a real SQL engine (H2 in MySQL mode, Hibernate DDL off). The
 * production V9 uses MySQL's DROP CHECK syntax, which H2 does not parse; the test executes the same
 * file with that clause rewritten to the H2-equivalent DROP CONSTRAINT. This validates the
 * constraint definition and migration effect, but is NOT a substitute for real MySQL verification.
 *
 * <p>中文：针对真实 SQL 引擎（MySQL 模式的 H2，Hibernate DDL 关闭）的 V9 迁移测试。生产 V9 使用 MySQL 的 DROP CHECK 语法，H2
 * 无法解析；测试将同一文件的该子句改写为等价的 DROP CONSTRAINT 后执行。本测试验证约束定义与迁移效果， 但不替代真实 MySQL 验证。
 */
class InquiryV9MigrationTest {
  private static final String SCHEMA = "schema.sql";
  private static final String V7_BASELINE = "db/migration-test/V7_inquiries_baseline.sql";
  private static final String V8 = "db/migration/V8__inquiry_data_model.sql";
  private static final String V9 = "db/migration/V9__allow_manual_update_handling_action.sql";

  private Connection connection;

  @BeforeEach
  void openFreshDatabase() throws Exception {
    String url =
        "jdbc:h2:mem:v9_"
            + UUID.randomUUID().toString().replace("-", "")
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
    connection = DriverManager.getConnection(url, "sa", "");
  }

  @AfterEach
  void closeDatabase() throws Exception {
    if (connection != null && !connection.isClosed()) {
      connection.close();
    }
  }

  private void apply(String resource) throws Exception {
    ScriptUtils.executeSqlScript(connection, new ClassPathResource(resource));
  }

  /**
   * EN: Apply the production V9 file with only engine-specific syntax adapted. The production file
   * MUST be a single ALTER TABLE (DROP CHECK + ADD CONSTRAINT in one statement) so MySQL 8 applies
   * it atomically. H2 cannot parse multiple clauses in one ALTER, so after asserting that shape the
   * test rewrites it into two H2 statements; atomicity itself is verified against real MySQL in
   * T6-8, not here. 中文：以最小语法适配执行生产 V9。生产文件必须为单条 ALTER TABLE（同一语句内 DROP CHECK + ADD CONSTRAINT），以便
   * MySQL 8 原子执行。H2 不支持一条 ALTER 带多个子句，因此断言该结构后改写为两条 H2 语句执行；原子性由 T6-8 真实 MySQL 验证，不在此处验证。
   */
  private void applyV9ToH2() throws Exception {
    String sql;
    try (var stream = new ClassPathResource(V9).getInputStream()) {
      sql = StreamUtils.copyToString(stream, StandardCharsets.UTF_8);
    }
    // EN: Guard the production shape: one ALTER, both clauses together.
    // 中文：守护生产脚本结构：一条 ALTER，两个子句同在。
    assertThat(sql).containsOnlyOnce("ALTER TABLE inquiry_handling_record");
    assertThat(sql).contains("DROP CHECK chk_inquiry_handling_action,");
    assertThat(sql).contains("ADD CONSTRAINT chk_inquiry_handling_action");
    String h2Sql =
        sql.replace(
                "DROP CHECK chk_inquiry_handling_action,",
                "DROP CONSTRAINT chk_inquiry_handling_action;\nALTER TABLE inquiry_handling_record")
            .replace("DROP CHECK check ", "DROP CONSTRAINT check ");
    ScriptUtils.executeSqlScript(
        connection, new ByteArrayResource(h2Sql.getBytes(StandardCharsets.UTF_8)));
  }

  private void execute(String sql) throws SQLException {
    try (Statement s = connection.createStatement()) {
      s.execute(sql);
    }
  }

  private int count(String sql) throws SQLException {
    try (Statement s = connection.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private long seedInquiry(String key) throws SQLException {
    String sql =
        "INSERT INTO inquiries (idempotency_key, customer_email, subject, body, category) "
            + "VALUES (?, ?, ?, ?, 'REFUND')";
    try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, key);
      ps.setString(2, key + "@example.com");
      ps.setString(3, "subject-" + key);
      ps.setString(4, "body-" + key);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        keys.next();
        return keys.getLong(1);
      }
    }
  }

  private void addRecord(long inquiryId, String actionType) throws SQLException {
    execute(
        "INSERT INTO inquiry_handling_record (inquiry_id, action_type, new_value) VALUES ("
            + inquiryId
            + ", '"
            + actionType
            + "', '{\"status\":\"PENDING\"}')");
  }

  @Test
  @DisplayName("V8 rejects MANUAL_UPDATE; V9 adds it without touching existing rows")
  void v9EnablesManualUpdateAndPreservesHistory() throws Exception {
    apply(V7_BASELINE);
    apply(V8);
    long inquiryId = seedInquiry("v9-history");

    // EN: The defect exists before V9. 中文：V9 之前缺陷确实存在。
    assertThatThrownBy(() -> addRecord(inquiryId, "MANUAL_UPDATE"))
        .isInstanceOf(SQLException.class);
    addRecord(inquiryId, "CATEGORY_CHANGE");
    assertThat(count("SELECT COUNT(*) FROM inquiry_handling_record")).isEqualTo(1);

    applyV9ToH2();

    // EN: All action types actually written by InquiryServiceImpl must be accepted.
    // 中文：InquiryServiceImpl 实际写入的所有 action_type 都必须被允许。
    for (String action :
        new String[] {"MANUAL_UPDATE", "STATUS_CHANGE", "RESOLVE", "CLOSE", "REOPEN"}) {
      addRecord(inquiryId, action);
    }
    assertThat(count("SELECT COUNT(*) FROM inquiry_handling_record")).isEqualTo(6);

    // EN: Pre-existing history is unchanged. 中文：迁移前已有历史记录不受影响。
    try (Statement s = connection.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT new_value FROM inquiry_handling_record WHERE action_type = "
                    + "'CATEGORY_CHANGE'")) {
      rs.next();
      assertThat(rs.getString(1)).isEqualTo("{\"status\":\"PENDING\"}");
    }

    // EN: The CHECK still rejects illegal values. 中文：CHECK 仍然拒绝非法值。
    assertThatThrownBy(() -> addRecord(inquiryId, "NOT_A_REAL_ACTION"))
        .isInstanceOf(SQLException.class);
    assertThat(count("SELECT COUNT(*) FROM inquiry_handling_record")).isEqualTo(6);
  }

  @Test
  @DisplayName("schema.sql on a fresh database includes MANUAL_UPDATE in the CHECK")
  void freshSchemaAllowsManualUpdate() throws Exception {
    apply(SCHEMA);
    long inquiryId = seedInquiry("v9-fresh");
    addRecord(inquiryId, "MANUAL_UPDATE");
    addRecord(inquiryId, "STATUS_CHANGE");
    assertThat(count("SELECT COUNT(*) FROM inquiry_handling_record")).isEqualTo(2);
    assertThatThrownBy(() -> addRecord(inquiryId, "NOT_A_REAL_ACTION"))
        .isInstanceOf(SQLException.class);
    assertThat(count("SELECT COUNT(*) FROM inquiry_handling_record")).isEqualTo(2);
  }
}
