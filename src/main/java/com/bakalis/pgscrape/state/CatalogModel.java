package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.data.Relations.TableName;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The structure of a selection without object IDs, so that two databases can be compared.
 *
 * @param format goes up when older pgscrape versions could not read the file
 * @param domains domains are among the objects too, but only this record is compared
 * @param objects every other object
 * @param dependents what uses columns of these tables, also from outside the selection
 * @param rest what does not depend on how a version of PostgreSQL writes definitions
 */
public record CatalogModel(
    int format,
    int serverVersion,
    List<Table> tables,
    List<Index> indexes,
    List<Sequence> sequences,
    List<EnumType> enums,
    List<Domain> domains,
    List<Definition> objects,
    List<Dependent> dependents,
    Rest rest) {
  public static final int FORMAT = 4;

  /** Every schema that holds one of the objects, by name. */
  public Set<String> schemas() {
    var schemas = new TreeSet<String>();
    tables.forEach(o -> schemas.add(o.schema()));
    indexes.forEach(o -> schemas.add(o.schema()));
    sequences.forEach(o -> schemas.add(o.schema()));
    enums.forEach(o -> schemas.add(o.schema()));
    schemas.addAll(rest.schemas());
    objects.stream().filter(o -> o.schema() != null).forEach(o -> schemas.add(o.schema()));
    return schemas;
  }

  /**
   * @param partitionBound null if it is not a partition
   * @param replicaIdentity default, nothing, full, or index with its name
   * @param clustered name of the index that CLUSTER uses, or null
   */
  public record Table(
      String schema,
      String name,
      String persistence,
      String partitionKey,
      String partitionBound,
      List<TableName> parents,
      List<String> options,
      String replicaIdentity,
      String clustered,
      boolean rowSecurity,
      boolean forceRowSecurity,
      String accessMethod,
      List<Column> columns,
      List<Constraint> constraints) {
    public TableName id() {
      return new TableName(schema, name);
    }
  }

  /**
   * @param identity a for always, d for by default, or null
   * @param generated s for stored, v for virtual, or null; the expression is the default
   * @param storage null if it is that of the type
   * @param local false if the column only comes from a parent table
   */
  public record Column(
      String name,
      String type,
      boolean notNull,
      String defaultValue,
      String identity,
      String generated,
      String collation,
      String storage,
      String compression,
      Integer statistics,
      boolean local) {}

  /** {@code local} is false if it only comes from a parent table. */
  public record Constraint(String name, String type, String definition, boolean local) {}

  /**
   * An index that is not part of a constraint.
   *
   * @param valid false if building it concurrently failed
   * @param parent the index of the partitioned table that it belongs to, or null
   */
  public record Index(
      String schema,
      String name,
      TableName table,
      String definition,
      boolean unique,
      boolean valid,
      boolean partitioned,
      String parent) {}

  /** The owner is null if there is none, or if it is not selected. */
  public record Sequence(
      String schema,
      String name,
      String type,
      String start,
      String increment,
      String min,
      String max,
      String cache,
      boolean cycle,
      TableName owner,
      String ownerColumn,
      boolean identity) {
    public String options() {
      return "START WITH %s INCREMENT BY %s MINVALUE %s MAXVALUE %s CACHE %s %s"
          .formatted(start, increment, min, max, cache, cycle ? "CYCLE" : "NO CYCLE");
    }
  }

  public record EnumType(String schema, String name, List<String> labels) {}

  /**
   * Any other object.
   *
   * @param table the table or view it belongs to, or null
   * @param definition null if it is only in definitions.json
   * @param type the kind in SQL, such as FUNCTION
   * @param identity the name that SQL needs after the type
   * @param shape for a view, its columns; for a function, what CREATE OR REPLACE cannot change.
   *     Null if it can never be replaced in place
   */
  public record Definition(
      String kind,
      String schema,
      String name,
      TableName table,
      String definition,
      String type,
      String identity,
      String shape) {
    public ObjectKey key() {
      return new ObjectKey(kind, schema, name, table);
    }
  }

  public record Domain(
      String schema,
      String name,
      String type,
      String collation,
      boolean notNull,
      String defaultValue,
      List<Constraint> constraints) {
    public TableName id() {
      return new TableName(schema, name);
    }
  }

  /**
   * Something that stops a column from being dropped or getting another type.
   *
   * @param column null if it uses the table as a whole
   * @param generated true for a generated column, which a drop takes along
   * @param key null if it is not selected
   */
  public record Dependent(
      TableName table, String column, String object, boolean generated, ObjectKey key) {}

  /**
   * @param schemas the selected ones
   * @param uses what needs the objects, also from outside the selection
   * @param roles names of the roles that copied objects need
   * @param defaultPrivileges true if new objects get grants of their own, whether selected or not
   */
  public record Rest(
      List<String> schemas,
      List<Use> uses,
      List<Property> properties,
      List<Grants> grants,
      List<Publication> publications,
      List<Foreign> foreign,
      List<Setting> settings,
      List<String> roles,
      boolean defaultPrivileges) {}

  /**
   * @param user null if it is not selected
   * @param text names it
   * @param attached true if it goes when the other is dropped
   */
  public record Use(ObjectKey needs, ObjectKey user, String text, boolean attached) {}

  /**
   * What a comment, an owner or a grant is about.
   *
   * @param object the object it goes with; for a column or constraint, the table or type
   * @param type in SQL
   * @param sub name of the column or constraint, or null
   */
  public record Target(ObjectKey object, String type, String identity, String sub) {}

  /** {@code name} is comment, owner, tablespace, or label with its provider. */
  public record Property(Target target, String name, String value) {}

  /** Missing if they are what PostgreSQL gives by default. */
  public record Grants(Target target, String owner, List<Grant> list) {}

  /**
   * @param role null for the owner, and empty for everyone
   * @param privilege ALL if the owner has them all
   */
  public record Grant(String role, String privilege, boolean grantable) {}

  /**
   * @param scope what it covers without a list, or empty
   * @param outside how many tables and schemas it lists that are not selected
   */
  public record Publication(
      String name, String scope, String options, List<Member> members, int outside) {}

  /** {@code table} is null for a schema. The definition is what ADD needs. */
  public record Member(TableName table, String schema, String definition) {}

  /**
   * A foreign data wrapper, server or user mapping.
   *
   * @param fixed what cannot be altered
   */
  public record Foreign(
      ObjectKey object,
      String type,
      String identity,
      String fixed,
      String version,
      List<Option> options) {}

  /** The value is null for what may be a password. */
  public record Option(String name, String value) {}

  /** Of ALTER DATABASE ... SET. */
  public record Setting(String name, String value) {}
}
