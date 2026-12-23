import 'server-only';
import { createStore, type Product } from '@stuvvion/stuvgraph';

const storeKey = process.env.STUVCOMMERCE_STORE_KEY;
const store = storeKey ? createStore({ storeKey, baseUrl: process.env.STUVCOMMERCE_URL }) : null;

/** Si la tienda no responde, la página se muestra sin los productos. */
export async function getProducts(ids: string[] | undefined): Promise<Product[]> {
    if (!store) return [];
    return store.products(ids, { next: { revalidate: 60 } }).catch((e) => { console.error('StuvCommerce:', e); return []; });
}
