import type { MetadataRoute } from 'next';
import { allSlugs } from '@/lib/stuvgraph';

export const revalidate = 3600;

export default async function sitemap(): Promise<MetadataRoute.Sitemap> {
    const site = process.env.SITE_URL ?? 'http://localhost:3000';
    const [posts, pages] = await Promise.all([allSlugs('post'), allSlugs('page')]);
    return [
        { url: site },
        ...posts.map((p) => ({ url: `${site}/blog/${p.slug}`, lastModified: p.updatedAt })),
        ...pages.map((p) => ({ url: `${site}/${p.slug}`, lastModified: p.updatedAt })),
    ];
}
