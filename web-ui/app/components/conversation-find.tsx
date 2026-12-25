"use client";

import * as React from "react";
import { useTranslation } from "react-i18next";
import { ChevronDownIcon, ChevronUpIcon, SearchIcon, XIcon } from "lucide-react";

import { getConversationMessageAnchorId } from "~/components/conversation-quick-jump";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { cn } from "~/lib/utils";

export interface ConversationFindItem {
  id: string;
  text: string;
}

interface ConversationFindProps {
  items: ConversationFindItem[];
  className?: string;
}

/**
 * In-conversation find bar: filters the already-loaded messages by plain text and jumps the
 * viewport between matching messages. Local only — it never calls the API, and the parent
 * remounts it per conversation (key={activeId}) so query/results never leak across chats.
 */
export function ConversationFind({ items, className }: ConversationFindProps) {
  const { t } = useTranslation();
  const [open, setOpen] = React.useState(false);
  const [query, setQuery] = React.useState("");
  const [appliedQuery, setAppliedQuery] = React.useState("");
  const [activeIndex, setActiveIndex] = React.useState(0);
  const inputRef = React.useRef<HTMLInputElement>(null);

  // Debounce the query (200ms) so typing in a long conversation does not re-scan on every key.
  React.useEffect(() => {
    if (!open) return;
    const handle = window.setTimeout(() => setAppliedQuery(query), 200);
    return () => window.clearTimeout(handle);
  }, [open, query]);

  React.useEffect(() => {
    if (!open) return;
    inputRef.current?.focus();
  }, [open]);

  const matches = React.useMemo(() => {
    const needle = appliedQuery.trim().toLowerCase();
    if (!needle) return [];
    return items.filter((item) => item.text.toLowerCase().includes(needle));
  }, [appliedQuery, items]);

  const jumpTo = React.useCallback((index: number, list: ConversationFindItem[]) => {
    if (list.length === 0) return;
    const wrapped = ((index % list.length) + list.length) % list.length;
    setActiveIndex(wrapped);
    const anchor = document.getElementById(getConversationMessageAnchorId(list[wrapped].id));
    anchor?.scrollIntoView({ behavior: "smooth", block: "center" });
  }, []);

  const matchesRef = React.useRef(matches);
  matchesRef.current = matches;

  // New (debounced) query → restart at the first match and jump to it.
  React.useEffect(() => {
    setActiveIndex(0);
    jumpTo(0, matchesRef.current);
  }, [appliedQuery, jumpTo]);

  const step = (delta: number) => {
    if (matches.length === 0) return;
    const current = Math.min(activeIndex, matches.length - 1);
    jumpTo(current + delta, matches);
  };

  const close = () => {
    setOpen(false);
    setQuery("");
    setAppliedQuery("");
    setActiveIndex(0);
  };

  const safeIndex = matches.length > 0 ? Math.min(activeIndex, matches.length - 1) : 0;
  const statusText =
    appliedQuery.trim().length === 0
      ? ""
      : matches.length === 0
        ? t("conversation_find.no_results")
        : t("conversation_find.count", { current: safeIndex + 1, total: matches.length });

  if (!open) {
    return (
      <div className={cn("pointer-events-none absolute top-3 right-3 z-30", className)}>
        <Button
          type="button"
          variant="outline"
          size="icon-sm"
          className="pointer-events-auto rounded-full shadow-sm"
          aria-label={t("conversation_find.open")}
          title={t("conversation_find.open")}
          onClick={() => setOpen(true)}
        >
          <SearchIcon className="size-4" />
        </Button>
      </div>
    );
  }

  return (
    <div
      data-conversation-find
      className={cn("absolute top-3 right-3 z-30 max-w-[calc(100%-1rem)]", className)}
    >
      <div className="pointer-events-auto flex items-center gap-1 rounded-full border bg-background/95 p-1 shadow-sm backdrop-blur">
        <Input
          ref={inputRef}
          value={query}
          onChange={(event) => setQuery(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === "Enter") {
              event.preventDefault();
              step(event.shiftKey ? -1 : 1);
            } else if (event.key === "Escape") {
              event.preventDefault();
              close();
            }
          }}
          placeholder={t("conversation_find.placeholder")}
          aria-label={t("conversation_find.placeholder")}
          className="h-8 w-40 rounded-full border-0 bg-transparent px-3 text-sm shadow-none focus-visible:ring-0 md:w-56"
        />
        <span className="min-w-8 px-1 text-center text-xs whitespace-nowrap text-muted-foreground tabular-nums">
          {statusText}
        </span>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="rounded-full"
          disabled={matches.length === 0}
          aria-label={t("conversation_find.prev")}
          title={t("conversation_find.prev")}
          onClick={() => step(-1)}
        >
          <ChevronUpIcon className="size-4" />
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="rounded-full"
          disabled={matches.length === 0}
          aria-label={t("conversation_find.next")}
          title={t("conversation_find.next")}
          onClick={() => step(1)}
        >
          <ChevronDownIcon className="size-4" />
        </Button>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          className="rounded-full"
          aria-label={t("conversation_find.close")}
          title={t("conversation_find.close")}
          onClick={close}
        >
          <XIcon className="size-4" />
        </Button>
      </div>
    </div>
  );
}
