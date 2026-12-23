# Plantillas de sitio

| Carpeta | Framework |
|---|---|
| `nextjs` | Next.js 16 (App Router) |
| `nuxt` | Nuxt 4 |

Las dos traen lo mismo: portada con las publicaciones, `/blog/{slug}`, páginas en `/{slug}` con sus secciones, metadatos, mapa del sitio, imágenes a medida, vista previa de borradores, visitas y pruebas A/B.

## Empezar
1. Copia la carpeta fuera de este repositorio.
2. En Studio › Settings › API marca `post` y `page` como contenido público.
3. Copia `.env.example` a `.env.local` (Next.js) o `.env` (Nuxt) y pon el identificador del proyecto.
4. `npm install && npm run dev`

Dependen de `@stuvvion/stuvgraph`, que todavía no está en npm. Mientras no se publique, genera el paquete con `npm install && npm pack` en `sdk/` e instálalo por su ruta: `npm install ../ruta/stuvvion-stuvgraph-0.1.0.tgz`.

## Conectar el resto
- **Secciones:** añade un componente por cada grupo de campos en `components/sections.tsx` (Next.js) o `app/components/CmsSections.vue` (Nuxt).
- **Productos de StuvCommerce:** conecta la tienda en Studio › Settings › Store, crea un grupo de campos «Products» con un campo de tipo `product` llamado `products` y pon la clave pública de la tienda en las variables.
- **Vista previa:** crea una clave con `entries:read`, ponla en el servidor y en Studio › Settings › General escribe `https://tu-sitio.com/api/preview?token={token}&type={type}&id={id}`.
- **Visitas y pruebas A/B:** añade el sitio en Studio › Observability y pon su clave pública en las variables.

Un cambio publicado tarda alrededor de un minuto en verse. Con un aviso de despliegue a Vercel o Netlify el sitio se vuelve a generar entero, y no hace falta salvo que lo exportes como estático.
