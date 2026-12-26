import { createBrowserRouter, RouterProvider } from 'react-router-dom';
import { paths } from '@/lib/paths';
import Account from './pages/Account';

const router = createBrowserRouter([
  {
    path: paths.orders.path,
    lazy: () => import('./pages/Orders'),
    children: [{ path: ':id', element: <Account tab="orders" /> }],
  },
  { path: '/account', element: <Account tab="profile" /> },
]);

export const App = () => <RouterProvider router={router} />;
