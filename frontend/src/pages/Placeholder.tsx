export interface PlaceholderProps {
  title: string;
  description: string;
}

/** Раздел-заготовка этапа C01: без фиктивных данных, только пояснение. */
export function Placeholder({ title, description }: PlaceholderProps) {
  return (
    <section className="page" aria-labelledby="page-title">
      <h2 id="page-title">{title}</h2>
      <p>{description}</p>
      <p className="muted">Данные будут загружаться только с сервера; раздел появится на следующих этапах.</p>
    </section>
  );
}
