import { cookies, draftMode } from 'next/headers';
import { redirect } from 'next/navigation';
import { PREVIEW_COOKIE } from '@/lib/stuvgraph';

export async function GET() {
    (await cookies()).delete(PREVIEW_COOKIE);
    (await draftMode()).disable();
    redirect('/');
}
