import { cookies, draftMode } from 'next/headers';
import { redirect } from 'next/navigation';
import { PREVIEW_COOKIE, readPreview } from '@/lib/stuvgraph';

/** La ruta la construye el sitio con el tipo y el slug: nunca se redirige a una dirección recibida. */
const PATHS: Record<string, (slug: string) => string> = {
    post: (slug) => `/blog/${encodeURIComponent(slug)}`,
    page: (slug) => `/${encodeURIComponent(slug)}`,
};

/** Studio › Settings › General › Preview URL: https://tu-sitio.com/api/preview?token={token}&type={type}&id={id} */
export async function GET(request: Request) {
    const query = new URL(request.url).searchParams;
    const [token, type, id] = [query.get('token'), query.get('type') ?? '', query.get('id')];
    const path = Object.hasOwn(PATHS, type) ? PATHS[type] : undefined;
    const doc = token && id && path ? await readPreview(type, id, token) : null;
    const slug = doc?.data.attributes.slug;
    if (!token || !path || !slug) return new Response('Este enlace de vista previa no es válido o ha caducado.', { status: 401 });
    (await cookies()).set(PREVIEW_COOKIE, token, { httpOnly: true, secure: process.env.NODE_ENV === 'production', sameSite: 'lax', maxAge: 3600, path: '/' });
    (await draftMode()).enable();
    redirect(path(slug));
}
