import { Anchor, Button, Code, Table, Text } from '@mantine/core';
import { Fragment, useState, type ReactNode } from 'react';
import { Link } from 'react-router';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import type { AuditLog } from './api';
import { formatTime, hasAccountPage, outcomeLabels, shortId } from './format';

export function AuditLogTable({ logs }: { logs: AuditLog[] }) {
  const current = useCurrentStaff();
  const canViewAccount =
    current.status === 'ready' && current.can(...pages.accountDetail.permissions);
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(new Set());

  function toggle(auditId: string) {
    setExpanded((previous) => {
      const next = new Set(previous);
      if (!next.delete(auditId)) {
        next.add(auditId);
      }
      return next;
    });
  }

  return (
    <Table>
      <Table.Thead>
        <Table.Tr>
          <Table.Th>時間</Table.Th>
          <Table.Th>操作者</Table.Th>
          <Table.Th>動作</Table.Th>
          <Table.Th>資源</Table.Th>
          <Table.Th>結果</Table.Th>
          <Table.Th>詳細</Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {logs.map((log) => {
          const open = expanded.has(log.auditId);
          const time = formatTime(log.occurredAt ?? log.createdAt);
          return (
            <Fragment key={log.auditId}>
              <Table.Tr>
                <Table.Td>{time}</Table.Td>
                <Table.Td>
                  {canViewAccount && hasAccountPage(log) ? (
                    <Anchor
                      component={Link}
                      to={pages.accountDetail.path.replace(
                        ':accountId',
                        encodeURIComponent(log.actorId),
                      )}
                      aria-label={`檢視操作者 ${log.actorId}`}
                    >
                      {shortId(log.actorId)}
                    </Anchor>
                  ) : (
                    shortId(log.actorId)
                  )}{' '}
                  {log.actorRole}
                </Table.Td>
                <Table.Td>{log.action}</Table.Td>
                <Table.Td>
                  {log.resourceType} {shortId(log.resourceId)}
                </Table.Td>
                <Table.Td>{outcomeLabels[log.outcome] ?? log.outcome}</Table.Td>
                <Table.Td>
                  <Button
                    variant="subtle"
                    size="compact-sm"
                    aria-expanded={open}
                    aria-label={`${open ? '收合' : '展開'} ${time} ${log.action}`}
                    onClick={() => toggle(log.auditId)}
                  >
                    {open ? '收合' : '展開'}
                  </Button>
                </Table.Td>
              </Table.Tr>
              {open && (
                <Table.Tr>
                  <Table.Td colSpan={6}>
                    <AuditLogDetail log={log} />
                  </Table.Td>
                </Table.Tr>
              )}
            </Fragment>
          );
        })}
      </Table.Tbody>
    </Table>
  );
}

function json(value: Record<string, unknown> | null): ReactNode {
  return value ? <Code block>{JSON.stringify(value, null, 2)}</Code> : '—';
}

/** 只顯示清單回應中的資料，沒有另一支詳情 API。 */
function AuditLogDetail({ log }: { log: AuditLog }) {
  const fields: [string, ReactNode][] = [
    ['操作者 ID', log.actorId],
    ['操作者 Realm', log.actorRealm],
    ['資源 ID', log.resourceId],
    ['來源', log.source],
    ['原因', log.reason ?? '—'],
    ['異動前', json(log.beforeState)],
    ['異動後', json(log.afterState)],
    ['補充資料', json(log.metadata)],
    ['紀錄編號', log.auditId],
    ['correlationId', log.correlationId],
    ['traceId', log.traceId ?? '—'],
  ];

  return (
    <Table variant="vertical">
      <Table.Tbody>
        {fields.map(([label, value]) => (
          <Table.Tr key={label}>
            <Table.Th w={160}>{label}</Table.Th>
            <Table.Td>
              <Text component="div" size="sm" style={{ overflowWrap: 'anywhere' }}>
                {value}
              </Text>
            </Table.Td>
          </Table.Tr>
        ))}
      </Table.Tbody>
    </Table>
  );
}
