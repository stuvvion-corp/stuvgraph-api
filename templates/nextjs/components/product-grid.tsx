import { formatPrice } from '@stuvvion/stuvgraph';
import { getProducts } from '@/lib/store';

export async function ProductGrid({ title, ids }: { title?: string; ids?: string[] }) {
    const products = await getProducts(ids);
    if (!products.length) return null;
    return (
        <section>
            {title && <h2>{title}</h2>}
            <ul className="products">
                {products.map((p) => (
                    <li key={p.id}>
                        {/* La foto puede venir de cualquier dominio: next/image pediría autorizarlo antes. */}
                        {/* eslint-disable-next-line @next/next/no-img-element */}
                        {p.image && <img src={p.image.url} alt={p.image.alt ?? ''} loading="lazy" />}
                        <h3>{p.name}</h3>
                        <p>{p.maxPriceCents > p.priceCents && 'Desde '}{formatPrice(p.priceCents, p.currency, 'es')}{!p.available && ' · Agotado'}</p>
                    </li>
                ))}
            </ul>
        </section>
    );
}
