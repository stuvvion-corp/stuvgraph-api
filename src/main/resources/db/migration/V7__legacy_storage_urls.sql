-- Las URLs /storage/{id}/… del CMS Laravel se resuelven por este id sin conocer el proyecto.
CREATE INDEX assets_legacy_idx ON assets (legacy_id) WHERE legacy_id IS NOT NULL;
