-- Integraciones: CUSTOM (evento firmado, como hasta ahora), DEPLOY (Vercel, Netlify…: solo cuando cambia lo que ve el
-- público, y una vez por tanda de cambios) y SLACK (mensaje legible).
ALTER TABLE webhooks ADD COLUMN kind varchar(16) NOT NULL DEFAULT 'CUSTOM' CHECK (kind IN ('CUSTOM', 'DEPLOY', 'SLACK'));
