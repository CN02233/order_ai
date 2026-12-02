package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** EN: V12 migration tests against a real SQL engine. 中文：针对真实 SQL 引擎的 V12 迁移测试。 */
class ChatV12MigrationTest {
  private static final String V12 = "db/migration/V12__create_chat_session_tables.sql";
  private static final String SCHEMA = "schema.sql";

  private Connection connection;

  @BeforeEach
  void openFreshDatabase() throws Exception {
    String url =
        "jdbc:h2:mem:t9_v12_"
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

  private void execute(String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private int count(String sql) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getInt(1);
    }
  }

  private void assertTablesExist() throws SQLException {
    assertThat(
            count(
                "SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) IN "
                    + "('chat_sessions','chat_messages')"))
        .isEqualTo(2);
  }

  private void assertChatConstraintsWork() throws SQLException {
    execute(
        "INSERT INTO chat_sessions (customer_email, title, status) VALUES "
            + "('t9@example.com', 'T9', 'ACTIVE')");
    execute(
        "INSERT INTO chat_messages (session_id, sequence, sender_type, message_type, content, "
            + "processing_status) VALUES (1, 1, 'CUSTOMER', 'TEXT', 'hello', 'SUCCESS')");
    assertThat(count("SELECT COUNT(*) FROM chat_messages")).isEqualTo(1);

    assertThatThrownBy(
            () ->
                execute(
                    "INSERT INTO chat_messages (session_id, sequence, sender_type, message_type, "
                        + "content, processing_status) VALUES "
                        + "(1, 1, 'AI', 'TEXT', 'duplicate', 'SUCCESS')"))
        .isInstanceOf(SQLException.class);

    assertThatThrownBy(
            () ->
                execute(
                    "INSERT INTO chat_sessions (customer_email, title, status) VALUES "
                        + "('bad@example.com', 'bad', 'UNKNOWN')"))
        .isInstanceOf(SQLException.class);

    assertThatThrownBy(
            () ->
                execute(
                    "INSERT INTO chat_messages (session_id, sequence, sender_type, message_type, "
                        + "content, processing_status) VALUES "
                        + "(1, 2, 'ROBOT', 'TEXT', 'bad', 'SUCCESS')"))
        .isInstanceOf(SQLException.class);

    assertThat(count("SELECT COUNT(*) FROM chat_sessions")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM chat_messages")).isEqualTo(1);
  }

  @Test
  @DisplayName("V12 creates chat tables and constraints on an upgraded database")
  void v12CreatesChatTables() throws Exception {
    apply(V12);
    assertTablesExist();
    assertChatConstraintsWork();
  }

  @Test
  @DisplayName("schema.sql creates the same chat tables on a fresh database")
  void freshSchemaIncludesChatTables() throws Exception {
    apply(SCHEMA);
    assertTablesExist();
    assertChatConstraintsWork();
  }
}
