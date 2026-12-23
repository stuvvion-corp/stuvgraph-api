import Link from 'next/link';
import { CmsImage } from '@/components/cms-image';
import { listPosts } from '@/lib/stuvgraph';

export default async function Home() {
    const { data } = await listPosts();
    return (
        <>
            <h1>Publicaciones</h1>
            {data.length === 0 && <p>Todavía no hay nada publicado.</p>}
            <ul className="posts">
                {data.map(({ id, attributes: { slug, values } }) => (
                    <li key={id}>
                        <Link href={`/blog/${slug}`}><CmsImage src={values.image} alt="" /><h2>{values.title}</h2></Link>
                        {values.excerpt && <p>{values.excerpt}</p>}
                    </li>
                ))}
            </ul>
        </>
    );
}
