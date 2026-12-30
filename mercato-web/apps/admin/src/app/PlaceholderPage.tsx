import { Stack, Text, Title } from '@mantine/core';

export function PlaceholderPage({ title, screen }: { title: string; screen: string }) {
  return (
    <Stack>
      <Title order={2}>{title}</Title>
      <Text c="dimmed">這個頁面尚未實作（{screen}）。</Text>
    </Stack>
  );
}
