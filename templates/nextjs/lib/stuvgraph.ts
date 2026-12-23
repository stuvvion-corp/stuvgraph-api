import 'server-only';
import { createClient, StuvGraphError, type Doc, type List } from '@stuvvion/stuvgraph';
import { cookies, draftMode } from 'next/headers';

export const PREVIEW_COOKIE = 'stuvgraph_preview';
/** Segundos que una página guardada se da por buena antes de pedirla de nuevo. */
const REVALIDATE = 60;

export type Block = { __component: string; [field: string]: unknown };
export type Article = { title: string; content?: string; excerpt?: string; image?: string };
export type Page = Article & { sections?: Block[] };

const projectId = process.env.STUVGRAPH_PROJECT_ID;
const baseUrl = process.env.STUVGRAPH_URL;
if (!projectId) throw new Error('Falta STUVGRAPH_PROJECT_ID. Copia .env.example a .env.local.');

const site = createClient({ projectId, baseUrl });
const previews = process.env.STUVGRAPH_API_KEY ? createClient({ projectId, baseUrl, apiKey: process.env.STUVGRAPH_API_KEY }) : null;

const isGone = (e: unknown) => e instanceof StuvGraphError && e.status === 401;

/** La entrada tal como está en el editor; `null` si el enlace ya no sirve. */
export async function readPreview<V>(type: string, slugOrId: string, previewToken: string, locale?: string): Promise<Doc<V> | null> {
    if (!previews) return null;
    try {
        return await previews.get<V>(type, slugOrId, { previewToken, locale });
    } catch (e) {
        if (isGone(e)) return null;
        throw e;
    }
}

export async function getEntry<V>(type: 'post' | 'page', slug: string): Promise<Doc<V> | null> {
    if ((await draftMode()).isEnabled) {
        const token = (await cookies()).get(PREVIEW_COOKIE)?.value;
        const preview = token ? await readPreview<V>(type, slug, token) : null;
        if (preview) return preview;
    }
    return site.get<V>(type, slug, { fetchOptions: { next: { revalidate: REVALIDATE } } });
}

export const listPosts = (page = 1): Promise<List<Article>> => site.list<Article>('post', { page, pageSize: 12, fetchOptions: { next: { revalidate: REVALIDATE } } });

export async function allSlugs(type: 'post' | 'page') {
    const out: { slug: string; updatedAt: string }[] = [];
    for await (const { attributes: a } of site.all(type, { fetchOptions: { next: { revalidate: REVALIDATE } } })) {
        if (a.slug) out.push({ slug: a.slug, updatedAt: a.updatedAt });
    }
    return out;
}
