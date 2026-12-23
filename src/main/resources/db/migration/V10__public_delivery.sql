-- Lectura pública sin credencial, activada tipo a tipo. Por defecto nada es público.
ALTER TABLE content_types ADD COLUMN public_read boolean NOT NULL DEFAULT false;
