import type { Doc } from '@stuvvion/stuvgraph';
import type { Metadata } from 'next';
import type { Article } from './stuvgraph';

export function metadataOf(doc: Doc<Article> | null, path: string): Metadata {
    if (!doc) return {};
    const { seo, values } = doc.data.attributes;
    const title = seo?.title || values.title;
    const description = seo?.description || values.excerpt;
    return {
        title, description,
        alternates: { canonical: seo?.canonical || path },
        openGraph: { title, description, images: seo?.og_image || values.image || undefined },
        robots: seo?.noindex ? { index: false } : undefined,
    };
}
