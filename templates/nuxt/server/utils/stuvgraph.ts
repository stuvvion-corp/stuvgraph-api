import { createClient, StuvGraphError, type Client, type Doc } from '@stuvvion/stuvgraph';
import type { H3Event } from 'h3';

export const PREVIEW_COOKIE = 'stuvgraph_preview';
/** Segundos que una respuesta guardada se da por buena antes de pedirla de nuevo. */
const FRESH = 60;

function client(withKey: boolean): Client {
    const { projectId, url, apiKey } = useRuntimeConfig().stuvgraph;
    if (!projectId) throw createError({ statusCode: 500, message: 'Falta NUXT_STUVGRAPH_PROJECT_ID. Copia .env.example a .env.' });
    return createClient({ projectId, baseUrl: url, apiKey: withKey ? apiKey : undefined });
}

/** La entrada tal como está en el editor; `null` si el enlace ya no sirve. */
export async function readPreview<V>(type: string, slugOrId: string, previewToken: string): Promise<Doc<V> | null> {
    if (!useRuntimeConfig().stuvgraph.apiKey) return null;
    try {
        return await client(true).get<V>(type, slugOrId, { previewToken });
    } catch (e) {
        if (e instanceof StuvGraphError && e.status === 401) return null;
        throw e;
    }
}

const readPublic = defineCachedFunction((type: string, slug: string) => client(false).get<Page>(type, slug), { name: 'entry', maxAge: FRESH, getKey: (type: string, slug: string) => `${type}:${slug}` });
export const readPosts = defineCachedFunction(() => client(false).list<Article>('post', { pageSize: 12 }), { name: 'posts', maxAge: FRESH, getKey: () => 'first' });

export async function readEntry(event: H3Event, type: string, slug: string): Promise<Doc<Page> | null> {
    const token = getCookie(event, PREVIEW_COOKIE);
    if (token) {
        const preview = await readPreview<Page>(type, slug, token);
        if (preview) return preview;
    }
    return readPublic(type, slug);
}

export async function allSlugs(type: string) {
    const out: { slug: string; updatedAt: string }[] = [];
    for await (const { attributes: a } of client(false).all(type)) if (a.slug) out.push({ slug: a.slug, updatedAt: a.updatedAt });
    return out;
}
