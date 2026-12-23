import type { Experiment } from './experiments.js';

export type EntryStatus = 'DRAFT' | 'IN_REVIEW' | 'SCHEDULED' | 'PUBLISHED' | 'ARCHIVED';
export type Seo = { title?: string; description?: string; canonical?: string; og_image?: string; noindex?: boolean; [key: string]: unknown };

export type Entry<Values = Record<string, unknown>> = {
    type: string;
    id: string;
    attributes: {
        contentType: string;
        slug: string | null;
        status: EntryStatus;
        locale: string;
        values: Values;
        seo: Seo | null;
        version: number;
        publishedAt: string | null;
        createdAt: string;
        updatedAt: string;
    };
};
export type Doc<Values> = { data: Entry<Values>; meta?: { experiment?: Experiment } };
export type PageMeta = { currentPage: number; perPage: number; total: number; lastPage: number };
export type List<Values> = { data: Entry<Values>[]; meta: { page: PageMeta } };

export type ClientOptions = {
    /** Proyecto. Sin `apiKey` se lee el contenido público de este proyecto. */
    projectId?: string;
    /** Clave `cms_…`. Solo en el servidor: quien la vea puede usarla. */
    apiKey?: string;
    /** Por defecto, `https://cms.stuvvion.com/v2`. */
    baseUrl?: string;
    /** Idioma cuando la llamada no indica otro. Sin él, el principal del proyecto. */
    locale?: string;
    fetch?: typeof fetch;
};

/** Opciones propias de `fetch`, para lo que cada framework añade (por ejemplo `next: { revalidate: 60 }`). */
type FetchOptions = RequestInit & Record<string, unknown>;
export type ReadOptions = {
    locale?: string;
    /** Token de vista previa: muestra una entrada sin publicar. Necesita `apiKey`. */
    previewToken?: string;
    fetchOptions?: FetchOptions;
};
export type ListOptions = ReadOptions & {
    slug?: string;
    /** `publishedAt`, `createdAt`, `updatedAt` o `slug`; con `-` delante, descendente. */
    sort?: string;
    page?: number;
    /** Máximo 100. */
    pageSize?: number;
};

export class StuvGraphError extends Error {
    constructor(
        readonly status: number,
        /** Por ejemplo `not_found`, `forbidden` o `validation_failed`. */
        readonly code: string,
        message: string,
        readonly errors: Record<string, string> = {},
    ) {
        super(message);
        this.name = 'StuvGraphError';
    }
}

export interface Client {
    /** Una entrada por slug o id. `null` si no existe o no se puede ver. */
    get<Values = Record<string, unknown>>(type: string, slugOrId: string, options?: ReadOptions): Promise<Doc<Values> | null>;
    list<Values = Record<string, unknown>>(type: string, options?: ListOptions): Promise<List<Values>>;
    /** Todas las entradas, página a página. Para mapas del sitio y generación estática. */
    all<Values = Record<string, unknown>>(type: string, options?: Omit<ListOptions, 'page'>): AsyncGenerator<Entry<Values>, void, undefined>;
}

const DEFAULT_BASE = 'https://cms.stuvvion.com/v2';

export function createClient(options: ClientOptions): Client {
    const { projectId, apiKey, locale } = options;
    if (!projectId && !apiKey) throw new TypeError('createClient needs a projectId or an apiKey');
    const base = (options.baseUrl ?? DEFAULT_BASE).replace(/\/+$/, '');
    const root = apiKey ? `${base}/entries` : `${base}/public/content/${encodeURIComponent(projectId!)}`;

    async function read<T>(path: string, query: Record<string, string | number | undefined>, o: ReadOptions): Promise<T> {
        if (o.previewToken && !apiKey) throw new TypeError('previewToken needs a client with an apiKey');
        const url = new URL(root + path);
        for (const [key, value] of Object.entries(query)) if (value !== undefined) url.searchParams.set(key, String(value));
        const headers = new Headers(o.fetchOptions?.headers);
        headers.set('Accept', 'application/json');
        const language = o.locale ?? locale;
        if (apiKey) {
            headers.set('Authorization', `Bearer ${apiKey}`);
            if (projectId) headers.set('X-Project-Id', projectId);
            if (language) headers.set('X-Locale', language);
            if (o.previewToken) headers.set('X-Preview-Token', o.previewToken);
        } else if (language) {
            url.searchParams.set('locale', language); // en la URL, para que cualquier CDN lo distinga
        }
        // Un borrador no debe quedarse en la caché de nadie.
        const init: RequestInit = o.previewToken ? { ...o.fetchOptions, headers, cache: 'no-store' } : { ...o.fetchOptions, headers };
        const response = await (options.fetch ?? fetch)(url, init);
        if (response.ok) return (await response.json()) as T;
        const body = (await response.json().catch(() => ({}))) as { code?: string; message?: string; errors?: Record<string, string> | null };
        throw new StuvGraphError(response.status, body.code ?? 'http_error', body.message ?? `HTTP ${response.status}`, body.errors ?? {});
    }

    const list = <V>(type: string, o: ListOptions = {}) => read<List<V>>(`/${encodeURIComponent(type)}`, {
        'filter[slug]': o.slug, sort: o.sort ?? '-publishedAt', 'page[number]': o.page, 'page[size]': o.pageSize,
        // Con clave se podrían ver borradores: el sitio solo los quiere en vista previa.
        'filter[status]': apiKey && !o.previewToken ? 'PUBLISHED' : undefined,
    }, o);

    return {
        async get<V>(type: string, slugOrId: string, o: ReadOptions = {}) {
            try {
                return await read<Doc<V>>(`/${encodeURIComponent(type)}/${encodeURIComponent(slugOrId)}`, {}, o);
            } catch (e) {
                if (e instanceof StuvGraphError && e.status === 404) return null;
                throw e;
            }
        },
        list,
        async *all<V>(type: string, o: Omit<ListOptions, 'page'> = {}) {
            for (let page = 1; ; page++) {
                const result = await list<V>(type, { pageSize: 100, ...o, page });
                yield* result.data;
                if (page >= result.meta.page.lastPage) return;
            }
        },
    };
}
