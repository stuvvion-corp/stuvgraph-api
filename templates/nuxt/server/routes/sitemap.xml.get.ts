export default defineCachedEventHandler(async (event) => {
    const site = useRuntimeConfig().siteUrl.replace(/\/+$/, '');
    const [posts, pages] = await Promise.all([allSlugs('post'), allSlugs('page')]);
    const row = (path: string, date?: string) => `<url><loc>${site}${path}</loc>${date ? `<lastmod>${date}</lastmod>` : ''}</url>`;
    setHeader(event, 'Content-Type', 'application/xml');
    return `<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">${[
        row('/'), ...posts.map((p) => row(`/blog/${encodeURIComponent(p.slug)}`, p.updatedAt)), ...pages.map((p) => row(`/${encodeURIComponent(p.slug)}`, p.updatedAt)),
    ].join('')}</urlset>`;
}, { maxAge: 3600 });
