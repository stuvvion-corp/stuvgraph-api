# @stuvvion/stuvgraph

Cliente de StuvGraph para sitios y aplicaciones. Sin dependencias; funciona en Node 20 o superior, en el edge y en el navegador.

```ts
import { createClient, imageUrl } from '@stuvvion/stuvgraph';

type Post = { title: string; content?: string; image?: string };
const cms = createClient({ projectId: '…' });

const { data, meta } = await cms.list<Post>('post', { locale: 'es', pageSize: 12 });
const post = await cms.get<Post>('post', 'mi-articulo');       // null si no existe
for await (const entry of cms.all('page')) { /* todas, página a página */ }

imageUrl(post.data.attributes.values.image, { width: 828, ratio: '16:9' });
```

Con `projectId` se lee lo publicado de los tipos marcados como públicos (Studio › Settings › API › Public content), sin clave. Con `apiKey` se lee cualquier tipo y se puede usar `previewToken`; esa clave debe quedarse en el servidor.

`fetchOptions` se pasa a `fetch`, para la caché de cada framework: `{ fetchOptions: { next: { revalidate: 60 } } }`.

## Tipos
`GET /v2/schema?format=typescript` genera los tipos de tus grupos de campos.

## Pruebas A/B
Necesitan el script de observabilidad en la página. Solo en el navegador:

```ts
import { applyVariant, chooseVariant, trackConversion } from '@stuvvion/stuvgraph';

if (post.meta?.experiment) values = applyVariant(values, chooseVariant(post.meta.experiment));
trackConversion('compra');
```

## Webhooks
```ts
const valid = await verifyWebhook(rawBody, request.headers.get('x-stuvgraph-signature'), process.env.WEBHOOK_SECRET!);
```

## Publicar una versión
`npm test`, subir `version` en `package.json` y `npm publish` con una cuenta que tenga permiso en `@stuvvion`. Se publica como paquete privado (`publishConfig.access`); cámbialo a `public` si los clientes deben instalarlo sin acceso a la organización.
