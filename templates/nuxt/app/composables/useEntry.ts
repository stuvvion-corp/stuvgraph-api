import type { Doc } from '@stuvvion/stuvgraph';

/** Entrada de Studio con sus metadatos ya puestos en la página. Responde 404 si no existe. */
export async function useEntry(type: 'post' | 'page', slug: string, path: string) {
    const request = useFetch<Doc<Page>>(`/api/content/${type}/${encodeURIComponent(slug)}`, { key: `${type}:${slug}` });
    // Antes del await: después de él, Nuxt ya no sabe de qué página son los metadatos.
    const entry = computed(() => request.data.value?.data.attributes);
    const title = () => entry.value?.seo?.title || entry.value?.values.title;
    const description = () => entry.value?.seo?.description || entry.value?.values.excerpt;
    useSeoMeta({
        title, description, ogTitle: title, ogDescription: description,
        ogImage: () => entry.value?.seo?.og_image || entry.value?.values.image, robots: () => (entry.value?.seo?.noindex ? 'noindex' : undefined),
    });
    useHead({ link: [{ rel: 'canonical', href: () => entry.value?.seo?.canonical || path }] });

    const { data, error } = await request;
    if (error.value || !data.value) throw createError({ statusCode: error.value?.statusCode ?? 404, message: 'No encontrado', fatal: true });
    return data.value;
}
