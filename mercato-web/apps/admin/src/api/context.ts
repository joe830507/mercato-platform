import { createApiClient, type ApiClient } from '@mercato/api-client';
import { createContext, useContext } from 'react';

export const ApiContext = createContext<ApiClient>(createApiClient());

export function useApi(): ApiClient {
  return useContext(ApiContext);
}
