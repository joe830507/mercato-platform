import { Button } from '@mantine/core';
import { Link } from 'react-router';

import { pages } from '../../app/pages';
import { useCurrentStaff } from '../../auth/currentStaff';
import type { Category } from './api';

export function ViewProducts({ category }: { category: Category }) {
  const staff = useCurrentStaff();
  if (staff.status !== 'ready' || !staff.can(...pages.products.permissions)) return null;
  return (
    <Button
      variant="subtle"
      component={Link}
      to={{
        pathname: pages.products.path,
        search: '?' + new URLSearchParams({ categoryId: category.categoryId }),
      }}
    >
      查看商品
    </Button>
  );
}
