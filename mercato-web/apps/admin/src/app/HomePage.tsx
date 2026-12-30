import { Stack, Text, Title } from '@mantine/core';

export function HomePage() {
  return (
    <Stack>
      <Title order={2}>首頁</Title>
      <Text>請從左側選單選擇功能。</Text>
    </Stack>
  );
}
