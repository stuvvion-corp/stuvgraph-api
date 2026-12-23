import { notFound } from 'next/navigation';
import { ArticleBody } from '@/components/experiment';
import { metadataOf } from '@/lib/metadata';
import { allSlugs, getEntry, type Article } from '@/lib/stuvgraph';

type Props = { params: Promise<{ slug: string }> };

export const generateStaticParams = () => allSlugs('post');

export async function generateMetadata({ params }: Props) {
    const { slug } = await params;
    return metadataOf(await getEntry<Article>('post', slug), `/blog/${slug}`);
}

export default async function Post({ params }: Props) {
    const { slug } = await params;
    const post = await getEntry<Article>('post', slug);
    if (!post) notFound();
    return <article><ArticleBody values={post.data.attributes.values} experiment={post.meta?.experiment} /></article>;
}
