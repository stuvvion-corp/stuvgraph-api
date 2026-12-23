import { createStore, type Product } from '@stuvvion/stuvgraph';

/** Productos elegidos en una sección. Si la tienda no responde, la página se muestra sin ellos. */
export default defineCachedEventHandler(async (event): Promise<Product[]> => {
    const { storeKey, url } = useRuntimeConfig().stuvcommerce;
    const ids = String(getQuery(event).ids ?? '').split(',').filter(Boolean).slice(0, 50);
    if (!storeKey || !ids.length) return [];
    return createStore({ storeKey, baseUrl: url }).products(ids).catch((e) => { console.error('StuvCommerce:', e); return []; });
}, { maxAge: 60, name: 'products', getKey: (event) => String(getQuery(event).ids ?? '') });
