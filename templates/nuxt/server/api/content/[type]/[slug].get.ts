export default defineEventHandler(async (event) => {
    const type = getRouterParam(event, 'type') ?? '';
    const slug = getRouterParam(event, 'slug', { decode: true }) ?? '';
    const doc = ['post', 'page'].includes(type) ? await readEntry(event, type, slug) : null;
    if (!doc) throw createError({ statusCode: 404, message: 'No encontrado' });
    return doc;
});
