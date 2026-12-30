package com.bakalis.pgscrape.catalog;

/** The kinds of object pgscrape knows, with the setting under `include` that copies each. */
public enum Kind {
  TABLE(null, "table", Scope.SCHEMA),
  SCHEMA(null, "schema", Scope.DATABASE),
  VIEW("views", "view", Scope.SCHEMA),
  MATERIALIZED_VIEW("materialized_views", "materialized view", Scope.SCHEMA),
  TRIGGER("triggers", "trigger", Scope.RELATION),
  INDEX("indexes", "index", Scope.RELATION),
  FOREIGN_KEY("foreign_keys", "foreign key", Scope.RELATION),
  POLICY("policies", "policy", Scope.RELATION),
  RULE("rules", "rule", Scope.RELATION),
  STATISTICS("extended_statistics", "extended statistics", Scope.RELATION),
  FUNCTION("functions", "function", Scope.SCHEMA),
  TYPE("types", "type", Scope.SCHEMA),
  SEQUENCE("sequences", "sequence", Scope.SCHEMA),
  OPERATOR("operators", "operator", Scope.SCHEMA),
  OPERATOR_CLASS("operators", "operator class", Scope.SCHEMA),
  OPERATOR_FAMILY("operators", "operator family", Scope.SCHEMA),
  CAST("operators", "cast", Scope.SCHEMA),
  COLLATION("collations", "collation", Scope.SCHEMA),
  CONVERSION("collations", "conversion", Scope.SCHEMA),
  TEXT_SEARCH("text_search", "text search object", Scope.SCHEMA),
  FOREIGN_TABLE("foreign_data", "foreign table", Scope.SCHEMA),
  FOREIGN_DATA_WRAPPER("foreign_data", "foreign data wrapper", Scope.DATABASE),
  FOREIGN_SERVER("foreign_data", "foreign server", Scope.DATABASE),
  USER_MAPPING("user_mappings", "user mapping", Scope.DATABASE),
  EXTENSION("extensions", "extension", Scope.DATABASE),
  LANGUAGE("languages", "language", Scope.DATABASE),
  TRANSFORM("languages", "transform", Scope.DATABASE),
  ACCESS_METHOD("languages", "access method", Scope.DATABASE),
  PUBLICATION("publications", "publication", Scope.DATABASE),
  SUBSCRIPTION("subscriptions", "subscription", Scope.DATABASE),
  EVENT_TRIGGER("event_triggers", "event trigger", Scope.DATABASE),
  DEFAULT_PRIVILEGES("default_privileges", "default privileges", Scope.DATABASE);

  /** Where an object of this kind lives. */
  public enum Scope {
    RELATION,
    SCHEMA,
    DATABASE
  }

  private final String setting;
  private final String label;
  private final Scope scope;

  Kind(String setting, String label, Scope scope) {
    this.setting = setting;
    this.label = label;
    this.scope = scope;
  }

  /** Null for what is always copied. */
  public String setting() {
    return setting;
  }

  public String label() {
    return label;
  }

  public Scope scope() {
    return scope;
  }

  public boolean isRelation() {
    return this == TABLE || this == VIEW || this == MATERIALIZED_VIEW || this == FOREIGN_TABLE;
  }

  /** The kinds of table that a view or function can need from outside the selection. */
  public boolean isTable() {
    return this == TABLE || this == FOREIGN_TABLE;
  }
}
