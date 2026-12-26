import { OrderForm } from '../orders/OrderForm';

const refresh = () => window.location.reload();

export default function Orders() {
  return <OrderForm onDone={refresh} />;
}
