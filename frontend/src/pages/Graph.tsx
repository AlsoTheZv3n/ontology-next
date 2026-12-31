import { useMutation, useQuery } from '@tanstack/react-query'
import cytoscape, { type Core } from 'cytoscape'
import { useEffect, useRef, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { gql } from '@/lib/http'
import type { Properties } from '@/lib/types'
import { showValue } from '@/lib/format'
import { Badge, Button, Card, ErrorBox, Page } from '@/ui'

interface Node { id: string; objectType: string; label: string; properties: Properties }
interface Edge { id: string; sourceId: string; targetId: string; label: string }
interface GraphData { nodes: Node[]; edges: Edge[]; truncated: boolean }

const load = (id: string) => gql<{ loadObjectGraph: GraphData }>('query($id: ID!) { loadObjectGraph(rootObjectId: $id, depth: 1) { nodes { id objectType label properties } edges { id sourceId targetId label } truncated } }', { id }).then(d => d.loadObjectGraph)
const COLOURS = ['#60a5fa', '#34d399', '#fbbf24', '#f472b6', '#a78bfa', '#fb923c', '#22d3ee', '#a3e635']

/** The neighbourhood of an object. A double click on a node adds its neighbours. */
export default function Graph() {
  const { id = '' } = useParams()
  const container = useRef<HTMLDivElement>(null)
  const graph = useRef<Core | null>(null)
  const colours = useRef(new Map<string, string>())
  const [legend, setLegend] = useState<[string, string][]>([])
  const [chosen, setChosen] = useState<Node | null>(null)
  const first = useQuery({ queryKey: ['graph', id], queryFn: () => load(id) })
  const expand = useMutation({ mutationFn: load, onSuccess: data => add(data) })

  function add(data: GraphData) {
    const cy = graph.current
    if (!cy) return
    for (const n of data.nodes) if (!colours.current.has(n.objectType)) colours.current.set(n.objectType, COLOURS[colours.current.size % COLOURS.length])
    const fresh = [
      ...data.nodes.filter(n => cy.getElementById(n.id).empty()).map(n => ({ group: 'nodes' as const, data: { ...n, colour: colours.current.get(n.objectType) } })),
      ...data.edges.filter(e => cy.getElementById(e.id).empty()).map(e => ({ group: 'edges' as const, data: { id: e.id, source: e.sourceId, target: e.targetId, label: e.label } })),
    ]
    cy.add(fresh)
    if (fresh.length > 0) cy.layout({ name: 'cose', animate: false, nodeRepulsion: () => 12_000, idealEdgeLength: () => 110, padding: 40 }).run()
    setLegend([...colours.current])
  }

  useEffect(() => {
    if (!container.current) return
    const cy = cytoscape({
      container: container.current, maxZoom: 2.5, minZoom: 0.2,
      style: [
        { selector: 'node', style: { label: 'data(label)', 'background-color': 'data(colour)', color: '#dae2fd', 'font-size': 11, 'text-valign': 'bottom', 'text-margin-y': 6, width: 26, height: 26, 'text-max-width': '130px', 'text-wrap': 'ellipsis' } },
        { selector: 'node:selected', style: { 'border-width': 3, 'border-color': '#ffffff' } },
        { selector: 'edge', style: { label: 'data(label)', 'curve-style': 'bezier', 'target-arrow-shape': 'triangle', width: 1.2, 'line-color': '#45526e', 'target-arrow-color': '#45526e', color: '#8892a8', 'font-size': 9, 'text-rotation': 'autorotate' } },
      ],
    })
    graph.current = cy
    cy.on('tap', 'node', e => setChosen(e.target.data() as Node))
    cy.on('dbltap', 'node', e => expand.mutate(e.target.id()))
    return () => { cy.destroy(); graph.current = null }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- one graph per page; expand is stable enough
  }, [])
  useEffect(() => { if (first.data) add(first.data) }, [first.data])

  return (
    <Page title="Graph" description="Choose a node to see it. A double click adds its neighbours." actions={<div className="flex flex-wrap gap-3">{legend.map(([type, colour]) => <span key={type} className="flex items-center gap-1.5 text-xs"><span className="size-2.5 rounded-full" style={{ background: colour }} />{type}</span>)}</div>}>
      <ErrorBox error={first.error ?? expand.error} />
      <div className="grid gap-5 lg:grid-cols-[1fr_300px]">
        <Card padded={false}><div ref={container} role="img" aria-label="Graph of linked objects" className="h-[68vh] w-full" /></Card>
        <Card title={chosen ? chosen.label : 'Nothing chosen'} actions={chosen && <Badge>{chosen.objectType}</Badge>}>
          {chosen ? <div className="space-y-4">
            <dl className="space-y-2 text-sm">{Object.entries(chosen.properties).slice(0, 12).map(([k, v]) => <div key={k}><dt className="text-xs text-on-surface-dim">{k}</dt><dd className="break-words">{showValue(v)}</dd></div>)}</dl>
            <div className="flex gap-2"><Button disabled={expand.isPending} onClick={() => expand.mutate(chosen.id)}>Expand</Button><Link className="inline-flex h-9 items-center rounded-lg bg-accent px-3.5 text-sm font-medium text-white" to={`/objects/${chosen.id}`}>Open</Link></div>
          </div> : <p className="text-sm text-on-surface-dim">Choose a node in the graph.</p>}
          {(first.data?.truncated || expand.data?.truncated) && <p className="mt-4 text-xs text-warning">There are more neighbours than are shown.</p>}
        </Card>
      </div>
    </Page>
  )
}
