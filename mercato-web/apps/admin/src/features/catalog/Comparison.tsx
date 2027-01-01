import { Table, Text } from '@mantine/core';
export function Comparison({
  rows,
  conflict,
}: {
  rows: { label: string; current?: string | null; input?: string | null }[];
  conflict: 'version' | 'network' | 'archived';
}) {
  if (!rows.length) {
    if (conflict === 'network') return <Text>目前的內容與你輸入的相同，不需要再送一次。</Text>;
    if (conflict === 'version')
      return <Text>你要修改的欄位沒有被改動，商品的其他內容已更新。</Text>;
    return null;
  }
  return (
    <Table style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>欄位</Table.Th>
          <Table.Th>目前的內容</Table.Th>
          <Table.Th>你輸入的內容</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {rows.map(({ label, current, input }) => (
          <Table.Tr key={label}>
            <Table.Th>{label}</Table.Th>
            <Table.Td>{current || '—'}</Table.Td>
            <Table.Td>{input || '—'}</Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  );
}
