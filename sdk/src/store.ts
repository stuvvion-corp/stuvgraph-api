import { StuvGraphError } from './client.js';

export type Product = {
    id: string;
    slug: string;
    name: string;
    brand: string | null;
    currency: string;
    /** Precio más bajo a la venta, en centavos. */
    priceCents: number;
    maxPriceCents: number;
    /** Precio anterior, si está rebajado. */
    compareAtCents: number | null;
    image: { url: string; alt: string | null } | null;
    variantCount: number;
    available: boolean;
    sku: string | null;
};

export type StoreOptions = {
    /** Clave pública de la tienda, `sck_…`. Puede ir en el navegador si el dominio está permitido en StuvCommerce. */
    storeKey: string;
    /** Por defecto, `https://shop.stuvvion.com`. */
    baseUrl?: string;
    fetch?: typeof fetch;
};

export interface Store {
    /** Productos elegidos en un campo de tipo «product», en ese orden. Los que ya no están a la venta no aparecen. */
    products(ids: string[] | null | undefined, fetchOptions?: RequestInit & Record<string, unknown>): Promise<Product[]>;
}

/** StuvCommerce acepta como máximo estos ids en cada petición. */
const MAX_IDS = 50;

/** Productos de StuvCommerce. El contenido guarda solo su id: el precio y las existencias se leen siempre de la tienda. */
export function createStore({ storeKey, baseUrl = 'https://shop.stuvvion.com', fetch: send = fetch }: StoreOptions): Store {
    if (!storeKey) throw new TypeError('createStore needs a storeKey');
    return {
        async products(ids, fetchOptions = {}) {
            const wanted = [...new Set(ids ?? [])];
            const pages: Promise<Product[]>[] = [];
            for (let i = 0; i < wanted.length; i += MAX_IDS) pages.push(read(wanted.slice(i, i + MAX_IDS), fetchOptions));
            return (await Promise.all(pages)).flat();
        },
    };

    async function read(ids: string[], fetchOptions: RequestInit): Promise<Product[]> {
        const url = new URL(`${baseUrl.replace(/\/+$/, '')}/store/v1/products`);
        url.searchParams.set('ids', ids.join(','));
        const headers = new Headers(fetchOptions.headers);
        headers.set('X-Store-Key', storeKey);
        const response = await send(url, { ...fetchOptions, headers });
        if (response.ok) return ((await response.json()) as { items: Product[] }).items;
        const body = (await response.json().catch(() => ({}))) as { code?: string; message?: string };
        throw new StuvGraphError(response.status, body.code ?? 'http_error', body.message ?? `HTTP ${response.status}`);
    }
}

/** `1250` y `USD` → `$12.50`, con el formato del idioma. */
export function formatPrice(cents: number, currency: string, locale?: string): string {
    return new Intl.NumberFormat(locale, { style: 'currency', currency }).format(cents / 100);
}
