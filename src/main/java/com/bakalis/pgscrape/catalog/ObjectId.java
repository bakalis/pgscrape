package com.bakalis.pgscrape.catalog;

/** What PostgreSQL uses to identify any object: the catalog it is in, and its OID there. */
public record ObjectId(long catalog, long oid) implements Comparable<ObjectId> {
  public static final long TYPE = 1247;
  public static final long PROC = 1255;
  public static final long CLASS = 1259;
  public static final long AMOP = 2602;
  public static final long AMPROC = 2603;
  public static final long ATTRDEF = 2604;
  public static final long CONSTRAINT = 2606;
  public static final long OPCLASS = 2616;
  public static final long NAMESPACE = 2615;
  public static final long EXTENSION = 3079;
  public static final long OPFAMILY = 2753;
  public static final long PUBLICATION = 6104;
  public static final long PUBLICATION_REL = 6106;
  public static final long PUBLICATION_NAMESPACE = 6237;

  private static final long FIRST_USER_OID = 16384;
  private static final long PUBLIC_SCHEMA = 2200;

  /** True for what comes with every PostgreSQL database. The public schema can be dropped. */
  boolean isBuiltIn() {
    return oid < FIRST_USER_OID && !(catalog == NAMESPACE && oid == PUBLIC_SCHEMA);
  }

  @Override
  public int compareTo(ObjectId other) {
    int byCatalog = Long.compare(catalog, other.catalog);
    return byCatalog != 0 ? byCatalog : Long.compare(oid, other.oid);
  }
}
