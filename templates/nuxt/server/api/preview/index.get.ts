/** La ruta la construye el sitio con el tipo y el slug: nunca se redirige a una dirección recibida. */
const PATHS: Record<string, (slug: string) => string> = {
    post: (slug) => `/blog/${encodeURIComponent(slug)}`,
    page: (slug) => `/${encodeURIComponent(slug)}`,
};

/** Studio › Settings › General › Preview URL: https://tu-sitio.com/api/preview?token={token}&type={type}&id={id} */
export default defineEventHandler(async (event) => {
    const { token, type, id } = getQuery(event) as Record<string, string | undefined>;
    const path = type && Object.hasOwn(PATHS, type) ? PATHS[type] : undefined;
    const doc = token && id && path ? await readPreview(type!, id, token) : null;
    const slug = doc?.data.attributes.slug;
    if (!token || !path || !slug) throw createError({ statusCode: 401, message: 'Este enlace de vista previa no es válido o ha caducado.' });
    setCookie(event, PREVIEW_COOKIE, token, { httpOnly: true, secure: !import.meta.dev, sameSite: 'lax', maxAge: 3600, path: '/' });
    return sendRedirect(event, path(slug));
});
