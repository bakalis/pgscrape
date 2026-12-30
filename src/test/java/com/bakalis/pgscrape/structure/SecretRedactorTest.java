package com.bakalis.pgscrape.structure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SecretRedactorTest {
  @Test
  void hidesEveryUnknownOptionOfAUserMapping() {
    String sql =
        """
        -- Name: USER MAPPING bob SERVER s; Type: USER MAPPING
        CREATE USER MAPPING FOR bob SERVER s OPTIONS (
            password E's3cr''et\\\\x)',
            "odd ""key" 'hush',
            password_required 'false',
            "user" 'bob'
        );
        """;
    var redacted = SecretRedactor.redact(sql);
    assertThat(redacted.count()).isEqualTo(2);
    assertThat(redacted.sql())
        .contains("password 'CHANGE_ME'", "\"odd \"\"key\" 'CHANGE_ME'")
        .contains("password_required 'false'", "\"user\" 'bob'")
        .doesNotContain("s3cr", "hush");
  }

  @Test
  void keepsHarmlessOptionsOfAServer() {
    String sql = "CREATE SERVER s FOREIGN DATA WRAPPER w OPTIONS (\n    host 'h', api_key 'k'\n);";
    assertThat(SecretRedactor.redact(sql).sql()).contains("host 'h', api_key 'CHANGE_ME'");
  }

  @Test
  void hidesThePasswordInASubscription() {
    String sql =
        "CREATE SUBSCRIPTION s CONNECTION 'host=x password=''hid den'' dbname=y' PUBLICATION p;";
    assertThat(SecretRedactor.redact(sql).sql())
        .isEqualTo(
            "CREATE SUBSCRIPTION s CONNECTION 'host=x password=CHANGE_ME dbname=y' PUBLICATION p;");
  }

  @ParameterizedTest
  @CsvSource(
      quoteCharacter = '`',
      value = {
        "host=x user=u,host=x user=u",
        "password = secret host=x,password=CHANGE_ME host=x",
        "password='a\\'b c' host=x,password=CHANGE_ME host=x",
        "password=a\\ b host=x,password=CHANGE_ME host=x",
        "sslpassword=a,sslpassword=CHANGE_ME",
        "host=x password='open,password=CHANGE_ME",
        "postgresql://u:pw@h/db,postgresql://u:CHANGE_ME@h/db",
        "postgresql://h/db?user=u&password=pw&x=1,postgresql://h/db?user=u&password=CHANGE_ME&x=1",
        "postgresql://u@h/db,postgresql://u@h/db"
      })
  void readsBothFormsOfConnectionString(String connection, String expected) {
    assertThat(SecretRedactor.redactConnection(connection)).isEqualTo(expected);
  }
}
