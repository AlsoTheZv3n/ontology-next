import { Component, type ReactNode } from 'react'
import { Button, ErrorBox } from '@/ui'

export class ErrorBoundary extends Component<{ children: ReactNode }, { error: Error | null }> {
  state = { error: null as Error | null }

  static getDerivedStateFromError(error: Error) { return { error } }

  render() {
    if (!this.state.error) return this.props.children
    return (
      <div className="mx-auto mt-24 w-full max-w-lg space-y-4 px-6">
        <h1 className="font-display text-xl font-bold">This page has a problem</h1>
        <ErrorBox error={this.state.error} />
        <Button onClick={() => location.reload()}>Load again</Button>
      </div>
    )
  }
}
