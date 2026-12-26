export function Button({ onPress, ...rest }: any) {
  return <button onClick={onPress} {...rest} />;
}
