-- Enable the pgvector extension BEFORE any table references the vector type.
-- Runs first because V1 < V2 in Flyway ordering.
CREATE EXTENSION IF NOT EXISTS vector;
