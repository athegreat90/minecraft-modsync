import { expect, test, type Locator, type Page } from '@playwright/test';

// Keyboard behaviour of the inline panels on the built SPA: the first field takes focus, Escape cancels without writing and
// focus goes back to whatever opened the panel.

const FIRST = 'mod-01-1.21.1.jar';
const SECOND = 'mod-02-1.21.1.jar';

/** Records every API request that is not a read. */
function recordWrites(page: Page): string[] {
  const writes: string[] = [];
  page.on('request', (request) => {
    const { pathname } = new URL(request.url());
    if (pathname.startsWith('/ui/api/') && request.method() !== 'GET') {
      writes.push(`${request.method()} ${pathname}`);
    }
  });
  return writes;
}

const row = (page: Page, file: string) => page.locator('#mods-table tbody tr').filter({ has: page.getByRole('checkbox', { name: `Select ${file}` }) });
// By role and exact name: the edit section is labelled with the mod's name, which may itself contain the field's label.
const textbox = (page: Page, name: string) => page.getByRole('textbox', { name, exact: true });

async function press(page: Page, control: Locator, key = 'Enter'): Promise<void> {
  await control.focus();
  await page.keyboard.press(key);
}

test('Classify focuses Classification, and Escape returns to the row that opened it', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/servers/s1');

  for (const file of [FIRST, SECOND]) {
    const trigger = row(page, file).getByRole('button', { name: 'Classify' });
    await press(page, trigger);
    await expect(page.getByLabel('Classification', { exact: true })).toBeFocused();
    await page.keyboard.press('Tab');
    await expect(textbox(page, 'Reason')).toBeFocused();
    await page.keyboard.type('draft');

    await page.keyboard.press('Escape');

    await expect(page.locator('#classify-form')).toHaveCount(0);
    await expect(trigger).toBeFocused();
  }
  expect(writes).toEqual([]);
});

test('Mark as mine focuses the first field, and Escape returns to its row or the bulk button', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/servers/s1');

  const single = row(page, SECOND).getByRole('button', { name: 'Mark as mine' });
  await press(page, single);
  await expect(textbox(page, 'Display name')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(page.locator('#mine-form')).toHaveCount(0);
  await expect(single).toBeFocused();

  for (const file of [FIRST, SECOND]) {
    await press(page, page.getByRole('checkbox', { name: `Select ${file}` }), 'Space');
  }
  const bulk = page.getByRole('button', { name: 'Mark 2 selected as mine' });
  await press(page, bulk);
  await expect(page.getByLabel('Applies to')).toBeFocused();
  const confirmation = await page.locator('#mine-confirm').boundingBox();
  expect(Math.min(confirmation?.width ?? 0, confirmation?.height ?? 0), 'bulk confirmation checkbox').toBeGreaterThanOrEqual(24);
  await page.keyboard.press('Escape');
  await expect(page.locator('#mine-form')).toHaveCount(0);
  await expect(bulk).toBeFocused();
  await expect(page.getByRole('checkbox', { name: `Select ${FIRST}` })).toBeChecked();
  expect(writes).toEqual([]);
});

test('editing a registration focuses Display name, and Escape returns to its Edit button', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/user-created');
  const trigger = page.locator('tbody tr').filter({ hasText: 'Drill cart' }).getByRole('button', { name: 'Edit', exact: true });

  await press(page, trigger);
  await expect(textbox(page, 'Display name')).toBeFocused();
  await page.keyboard.press('Escape');

  await expect(page.getByRole('heading', { name: 'Edit Drill cart' })).toHaveCount(0);
  await expect(trigger).toBeFocused();
  expect(writes).toEqual([]);
});

test('the Edit registration link focuses Display name, and Escape lands on that registration', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/servers/s1');

  await press(page, page.getByRole('link', { name: 'Edit registration' }).first());
  await expect(textbox(page, 'Display name')).toBeFocused();
  await page.keyboard.press('Escape');

  await expect(page.locator('#edit-name')).toHaveCount(0);
  const listed = page.locator('tbody tr').filter({ hasText: 'A personal mod with an unreasonably long display name' });
  await expect(listed.getByRole('button', { name: 'Edit', exact: true })).toBeFocused();
  expect(writes).toEqual([]);
});

test('Escape cancels a manual preview without publishing, but not while publishing', async ({ page }) => {
  const writes = recordWrites(page);
  let release: () => void = () => undefined;
  const held = new Promise<void>((resolve) => (release = resolve));
  await page.route('**/ui/api/servers/s1/manual-publication/preview', (route) =>
    route.fulfill({
      json: {
        previewId: 'preview-1', serverId: 's1', serverName: 'Survival', minecraftVersion: '1.21.1', loader: 'fabric', loaderVersion: null,
        scanId: 'scan-2', currentRevision: 3, revision: 4, unchanged: false, blockers: [], files: [], removed: [],
      },
    }),
  );
  await page.route('**/ui/api/servers/s1/manual-publication/publish', async (route) => {
    await held;
    await route.fulfill({ json: { revision: 4 } });
  });
  await page.goto('/ui/servers/s1');
  const trigger = page.getByRole('button', { name: 'Preview manifest', exact: true });
  const heading = page.getByRole('heading', { name: 'Preview of revision 4' });

  await press(page, trigger);
  await expect(heading).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(heading).toHaveCount(0);
  await expect(trigger).toBeFocused();
  expect(writes).toEqual(['POST /ui/api/servers/s1/manual-publication/preview']);

  await page.keyboard.press('Enter');
  await expect(heading).toBeFocused();
  await press(page, page.getByRole('button', { name: 'Publish revision 4' }));
  await expect(page.locator('button[aria-busy="true"]')).toBeDisabled();
  await heading.focus();
  await page.keyboard.press('Escape');
  await expect(heading).toBeVisible();

  release();
  await expect(page.getByText('Revision 4 published.')).toBeVisible();
  expect(writes.filter((w) => w.endsWith('/publish'))).toHaveLength(1);
});

test('Escape outside Mark as mine is ignored, and inside it falls back to the mods heading when its row is filtered out', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/servers/s1');
  const trigger = row(page, SECOND).getByRole('button', { name: 'Mark as mine' });
  const name = textbox(page, 'Display name');
  const filter = page.getByLabel('Filter mods by file name');

  await trigger.click();
  await expect(name).toBeFocused();
  await name.fill('unsaved');
  await press(page, filter, 'Escape');
  await expect(page.locator('#mine-form')).toBeVisible();

  await filter.fill('mod-01');
  await expect(trigger).toHaveCount(0);
  await press(page, name, 'Escape');

  await expect(page.locator('#mine-form')).toHaveCount(0);
  await expect(page.getByRole('heading', { name: 'Server mods', exact: true })).toBeFocused();
  expect(writes).toEqual([]);
});

test('Escape from editing a registration that is no longer listed lands on the search field', async ({ page }) => {
  const writes = recordWrites(page);
  await page.goto('/ui/user-created?edit=1');
  const name = textbox(page, 'Display name');
  const search = page.getByLabel('Name or mod id');
  await expect(name).toBeFocused();

  await search.fill('not-listed');
  // The mock server ignores the query, so answer with the empty list a filtering API would return.
  await page.route('**/ui/api/user-created-mods?*', (route) => route.fulfill({ json: [] }));
  await page.getByRole('button', { name: 'Search', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Edit', exact: true })).toHaveCount(0);
  await press(page, name, 'Escape');

  await expect(name).toHaveCount(0);
  await expect(search).toBeFocused();
  expect(writes).toEqual([]);
});
