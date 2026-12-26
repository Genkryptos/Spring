export const paths = {
  orders: { path: '/orders', getHref: (id: string) => `/orders/${id}` },
  account: { path: '/account', getHref: () => '/account' },
} as const;
