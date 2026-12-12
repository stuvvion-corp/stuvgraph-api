-- Capa de compatibilidad con la API JSON:API del CMS Laravel: el importador guarda aquí de qué grupo (`cpts`) viene
-- cada tipo y los nombres y tipos originales de sus campos, para responder con la misma forma que el PHP.
ALTER TABLE content_types ADD COLUMN legacy jsonb;
