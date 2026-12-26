import { useCallback, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { paths } from '@/lib/paths';
import { usePlaceOrder } from '#orders/usePlaceOrder';
import { Button } from './Button';

export const OrderForm = ({ onDone }: { onDone: () => void }) => {
  const [amount, setAmount] = useState(0);
  const navigate = useNavigate();
  const place = usePlaceOrder();
  const cancel = useCallback(() => {
    navigate(paths.account.getHref());
  }, [navigate]);
  return (
    <form
      onSubmit={(e) => {
        e.preventDefault();
        place.mutate(amount);
        onDone();
      }}
    >
      <input name="amount" type="number" required onChange={(e) => setAmount(Number(e.target.value))} />
      {amount > 100 && <Button onPress={() => navigate('/large')}>Large order</Button>}
      <Button disabled={amount === 0}>Place order</Button>
      <Button onPress={cancel}>Cancel</Button>
    </form>
  );
};
